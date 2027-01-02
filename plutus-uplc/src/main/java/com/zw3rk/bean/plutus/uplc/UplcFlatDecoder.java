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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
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
    // Profiled runs delegate to the cold twin below so this entry stays tiny (MaxInlineSize).
    if (PROFILE) {
      return decodeProfiled(bytes, language, protocolMajor, rules);
    }
    java.util.Objects.requireNonNull(rules, "rules");
    // The term/type/value decoders below are iterative over an explicit stack (no Java call-stack
    // recursion), so the explicit MAX_TERM_DEPTH cap — not the caller's -Xss — bounds nesting on
    // ANY caller thread: a deeply nested adversarial script fails closed with a clean
    // IllegalArgumentException instead of an uncatchable StackOverflowError, and no large-stack
    // worker handoff is needed. (lode/research/fuzzing/uplc-attack-surface.md U-1.)
    return decodeProgram(bytes, language, protocolMajor, rules);
  }

  /**
   * Cold profiled twin of {@link #decode}: the same decode with started/finished/failed
   * attribution. Never on the hot path.
   */
  private static UplcAst.Program decodeProfiled(
      byte[] bytes,
      CostModelParamOrder.PlutusLanguage language,
      int protocolMajor,
      PlutusRules rules) {
    java.util.Objects.requireNonNull(rules, "rules");
    final UplcProfile.Collector prof = UplcProfile.current();
    final boolean timed = prof != null && prof.timing;
    final long t0 = timed ? System.nanoTime() : 0L;
    if (prof != null) {
      UplcProfile.decodeStarted(bytes.length);
    }
    try {
      UplcAst.Program program = decodeProgram(bytes, language, protocolMajor, rules);
      if (prof != null) {
        UplcProfile.decodeFinished(timed ? System.nanoTime() - t0 : 0L);
      }
      return program;
    } catch (RuntimeException e) {
      if (prof != null) {
        UplcProfile.decodeFailed();
      }
      throw e;
    }
  }

  /**
   * The maximum term-nesting depth the decoder descends before failing closed. Far above any real
   * compiled script (a 100 000-deep term is ~50 KiB of pure Force/Apply spine) yet bounded so the
   * worker stack cannot overflow — an explicit, platform-independent boundary.
   */
  static final int MAX_TERM_DEPTH = 100_000;

  /**
   * Wave 9 Phase 1 instrumentation gate: when {@code -Dcardano.bean.uplc.profile=true}, the
   * decode-phase hooks below record into the thread-confined {@link UplcProfile} window collector.
   * Absent, the JIT eliminates every hook.
   */
  private static final boolean PROFILE = UplcProfile.ENABLED;

  /**
   * P-FLAT: the protocol version from which the ledger decoder bounds constr fields and constant
   * types — plutus 1.71.0.0, {@code PlutusLedgerApi/Common/Versions.hs:397-401} ({@code
   * maxBoundsByPV}: {@code if pv >= vanRossemPV then MaxBounds {mbHeader = 32, mbConstr = 1024}
   * else maxBound}). {@code SerialisedScript.hs scriptCBORDecoder} applies them ({@code
   * checkConstr} on the field count, {@code checkConstant} on {@code defaultUniSize} of the
   * constant's type). Plutus 1.73.0.0 drops the gate (unconditional {@code maxHeaderSize = 32},
   * {@code maxConstrFields = 1024}), so the bounds hold at every protocol version — but only under
   * the 1.73 rules. Under older rules the pre-vanRossem replay behaviour is preserved. Only the
   * gated (ledger) decode applies them, as only the ledger decoder does upstream.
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
    // Profiled runs delegate to the cold twin below so this hot method stays under C2's
    // FreqInlineSize.
    if (PROFILE) {
      return decodeProgramProfiled(bytes, language, protocolMajor, rules);
    }
    FlatReader r = new FlatReader(bytes);
    r.language = language;
    r.protocolMajor = protocolMajor;
    r.plutusRules = rules;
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
      // Cold failure path (only malformed-version scripts): factored out to keep this hot
      // method small; see failVersionUnavailable for the NDC-2 contract.
      throw failVersionUnavailable(r, unavailable);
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

  /**
   * Cold version-unavailable failure path shared by the hot and profiled program decoders. NDC-2:
   * the version is judged in PHASE 2 upstream, but the rest of the script is judged by
   * `deserialiseScript` in PHASE 1. Finish the decode so a caller can tell "decodes, but its
   * declared version is unavailable" (PlcVersionUnavailableException, a well-formed script) from
   * "does not even decode" (a plain IllegalArgumentException, a malformed one). Every caller of the
   * unchanged contract still sees one IllegalArgumentException carrying the version message, so
   * phase 2 behaves exactly as before.
   */
  private static RuntimeException failVersionUnavailable(FlatReader r, String unavailable) {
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
    return new PlcVersionUnavailableException(unavailable);
  }

  /**
   * Cold profiled twin of {@link #decodeProgram}: the same program decode with version and
   * end-validation phase attribution. Never on the hot path.
   */
  private static UplcAst.Program decodeProgramProfiled(
      byte[] bytes,
      CostModelParamOrder.PlutusLanguage language,
      int protocolMajor,
      PlutusRules rules) {
    FlatReader r = new FlatReader(bytes);
    r.language = language;
    r.protocolMajor = protocolMajor;
    r.plutusRules = rules;
    final UplcProfile.Collector prof = UplcProfile.current();
    final boolean timed = prof != null && prof.timing;
    long tVersion = timed ? System.nanoTime() : 0L;
    UplcAst.Version version = decodeVersion(r);
    if (timed) {
      prof.decodePhaseNs[UplcProfile.PHASE_VERSION] += System.nanoTime() - tVersion;
      prof.decodePhaseCount[UplcProfile.PHASE_VERSION]++;
    }
    if (r.versionOutOfRange != null && language == null) {
      // Ungated tooling path: no availability judgement to defer the version to, and a saturated
      // component would be a wrong version. Fail closed, as before.
      throw new IllegalArgumentException(r.versionOutOfRange);
    }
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
    r.version = version;
    if (unavailable != null) {
      throw failVersionUnavailable(r, unavailable);
    }
    UplcAst.Term term = decodeTerm(r);
    long tEnd = timed ? System.nanoTime() : 0L;
    r.requireEndAfterFiller(); // U-4: reject trailing bytes (RemainderError)
    if (timed) {
      prof.decodePhaseNs[UplcProfile.PHASE_END_VALIDATION] += System.nanoTime() - tEnd;
      prof.decodePhaseCount[UplcProfile.PHASE_END_VALIDATION]++;
    }
    if (r.freeIndex != null) {
      // Decoded whole, so only now: an index too wide for the AST is a phase-2 (checkScope)
      // failure.
      throw new FreeVariableException(r.freeIndex);
    }
    return new UplcAst.Program(version, term);
  }

  // ---- FlatReader -----------------------------------------------------------

  private static final VarHandle LONG_BE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  private static final class FlatReader {
    final byte[] buf;

    /**
     * 64-bit bit accumulator: {@link #acc} holds the next {@link #accBits} unconsumed stream bits
     * (big-endian, low bits last), refilled a byte at a time from {@code buf[next..]}. A refill
     * only happens with {@code accBits < 8}, so the shift never overflows the long. The logical
     * cursor is {@code next * 8 - accBits} bits consumed; the stream is byte-aligned iff {@code
     * accBits % 8 == 0}. Aligned raw-byte reads (byte-string chunks) flush the accumulator and
     * resume from a byte position — see {@link #alignedBytePosAndFlush} / {@link #resumeAtByte}.
     */
    long acc;

    int accBits;

    /** Next index into {@link #buf} not yet loaded into {@link #acc}. */
    int next;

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
     * The plutus release whose tables apply ({@link PlutusRules}), set by {@link
     * UplcFlatDecoder#decodeProgram} next to {@link #language}. Null only on paths that never set
     * it; every such path leaves {@link #language} null too, so the gated checks fail closed.
     */
    PlutusRules plutusRules;

    /**
     * Non-null when a version component exceeded {@code Integer.MAX_VALUE} (the message). The
     * component was saturated to {@code Integer.MAX_VALUE}, which keeps every comparison the
     * decoder makes (the {@code >= 1.1.0} Constr/Case gate, availability: a saturated version
     * equals no known version) the same as for the unbounded value. The saturated {@link #version}
     * is never returned: {@link #decodeProgram} throws once the term has been decoded.
     */
    String versionOutOfRange;

    /** The version components as written, unsaturated; {@link #versionText} renders them. */
    BigInteger versionMajor;

    BigInteger versionMinor;
    BigInteger versionPatch;

    /**
     * The version as written, for messages: built on demand (the error path only) and bounded, see
     * {@link UplcFlatDecoder#renderComponent}.
     */
    String versionText() {
      return renderComponent(versionMajor)
          + "."
          + renderComponent(versionMinor)
          + "."
          + renderComponent(versionPatch);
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

    /**
     * Whether the ledger decode bounds apply: the gated ledger decode from {@link
     * UplcFlatDecoder#VAN_ROSSEM_PV} on, or at any protocol version under the 1.73 rules (plutus
     * 1.73.0.0 dropped the {@code maxBoundsByPV} gate, so no {@code protocolMajor} floor there).
     */
    boolean ledgerDecodeBounds() {
      return language != null
          && (plutusRules == PlutusRules.DIJKSTRA_1_73 || protocolMajor >= VAN_ROSSEM_PV);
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

    /**
     * Refill the 64-bit bit accumulator so at least {@code n} bits ({@code n <= 8}) are buffered.
     * Loads 7 bytes (56 bits) in one big-endian word load whenever at least 8 bytes remain in
     * {@code buf} (since {@code accBits <= 7}, {@code accBits + 56 <= 63} never overflows the long
     * and preserves the exact byte-cursor invariant {@code next - (accBits >>> 3)}); falls back to
     * exact byte-at-a-time loads near the end of {@code buf} so truncation throws at the exact same
     * boundary.
     */
    private void refill(int n) {
      if (buf.length - next >= 8) {
        long word = ((long) LONG_BE.get(buf, next)) >>> 8;
        acc = (acc << 56) | word;
        accBits += 56;
        next += 7;
        return;
      }
      while (accBits < n) {
        if (next >= buf.length) {
          throw new IllegalArgumentException("flat: unexpected end");
        }
        acc = (acc << 8) | (buf[next++] & 0xFFL);
        accBits += 8;
      }
    }

    private void refillForTerm() {
      try {
        refill(4);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("flat: unexpected end of stream in term list", e);
      }
    }

    int readBit() {
      if (accBits == 0) {
        refill(1);
      }
      return (int) (acc >>> --accBits) & 1;
    }

    /**
     * P-FLAT: read an n-bit big-endian integer from the accumulator head. Bit-exact with the
     * bit-by-bit loop (same values, same {@code IllegalArgumentException("flat: unexpected end")}
     * on the same truncation boundary — the fill fails before any bit of an over-long field is
     * consumed, but a failed decode aborts the whole program either way, so the cursor position
     * after the throw is unobservable). Reads above 8 bits assemble byte-sized pieces.
     */
    int readBits(int n) {
      if (n > 8) {
        int v = 0;
        while (n > 0) {
          int take = Math.min(8, n);
          v = (v << take) | readBits(take);
          n -= take;
        }
        return v;
      }
      if (accBits < n) {
        refill(n);
      }
      accBits -= n;
      return (int) (acc >>> accBits) & ((1 << n) - 1);
    }

    /** Whether {@code n} more bits are available from the current cursor. */
    boolean hasBits(int n) {
      return accBits + ((long) (buf.length - next) << 3) >= n;
    }

    /** Whether the logical cursor sits on a byte boundary. */
    boolean atByteBoundary() {
      return (accBits & 7) == 0;
    }

    /**
     * The logical byte position at a byte boundary, flushing the accumulator so aligned raw-byte
     * reads can drive a plain byte cursor from there.
     */
    int alignedBytePosAndFlush() {
      int pos = next - (accBits >>> 3);
      acc = 0;
      accBits = 0;
      next = pos;
      return pos;
    }

    /** Resume bit reading at a byte position (after aligned raw-byte reads). */
    void resumeAtByte(int pos) {
      acc = 0;
      accBits = 0;
      next = pos;
    }

    /**
     * Read a 4-bit big-endian field (term and constant-type tags) from the accumulator head.
     * Bit-exact with {@code readBits(4)} — same values, same {@code IllegalArgumentException("flat:
     * unexpected end")} on the same truncation boundary.
     */
    int readTag4() {
      if (accBits < 4) {
        refill(4);
      }
      accBits -= 4;
      return (int) (acc >>> accBits) & 0xF;
    }

    /** Term-header 4-bit tag read wrapping EOF in the term-list message without hot try/catch. */
    int readTag4ForTerm() {
      if (accBits < 4) {
        refillForTerm();
      }
      accBits -= 4;
      return (int) (acc >>> accBits) & 0xF;
    }

    /** Read a 7-bit big-endian field (builtin tag). */
    int readBits7() {
      if (accBits < 7) {
        refill(7);
      }
      accBits -= 7;
      return (int) (acc >>> accBits) & 0x7F;
    }

    /**
     * Read 8 bits MSB-first from the accumulator head. Bit-exact with the {@code readBit() +
     * readBits(7)} sequence — same value, and the fill throws the exact same exception at the exact
     * same truncation boundary.
     */
    int readByte8() {
      if (accBits < 8) {
        refill(8);
      }
      accBits -= 8;
      return (int) (acc >>> accBits) & 0xFF;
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
      int b0 = readByte8();
      if ((b0 & 0x80) == 0) {
        return BigInteger.valueOf(b0 & 0x7F);
      }
      byte[] chunks = this.naturalChunks;
      chunks[0] = (byte) (b0 & 0x7F);
      int n = 1;
      boolean more = true;
      while (more) {
        int b = readByte8();
        more = (b & 0x80) != 0;
        if (n == chunks.length) {
          chunks = java.util.Arrays.copyOf(chunks, n * 2);
          this.naturalChunks = chunks;
        }
        chunks[n++] = (byte) (b & 0x7F);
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

    UplcAst.Const.IntegerValue readZigzagConst() {
      int b0 = readByte8();
      if ((b0 & 0x80) == 0) {
        int e = b0 & 0x7F;
        return UplcAst.Const.IntegerValue.of((e >>> 1) ^ -(e & 1));
      }
      byte[] chunks = this.naturalChunks;
      chunks[0] = (byte) (b0 & 0x7F);
      int n = 1;
      boolean more = true;
      while (more) {
        int b = readByte8();
        more = (b & 0x80) != 0;
        if (n == chunks.length) {
          chunks = java.util.Arrays.copyOf(chunks, n * 2);
          this.naturalChunks = chunks;
        }
        chunks[n++] = (byte) (b & 0x7F);
      }
      if (n <= 9) { // up to 63 bits: fits an unsigned 63-bit long
        long e = 0;
        for (int i = n - 1; i >= 0; i--) {
          e = (e << 7) | chunks[i];
        }
        return UplcAst.Const.IntegerValue.of((e >>> 1) ^ -(e & 1L));
      }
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
      BigInteger encoded = new BigInteger(1, magnitude);
      BigInteger decoded =
          encoded.testBit(0)
              ? encoded.add(BigInteger.ONE).negate().shiftRight(1)
              : encoded.shiftRight(1);
      return UplcAst.Const.IntegerValue.of(decoded);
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
        int b = readByte8();
        boolean more = (b & 0x80) != 0;
        long chunk = b & 0x7F;
        low |= chunk << (7 * i);
        if (!more) {
          return BigInteger.valueOf(low); // < 2^63, never negative
        }
      }
      // lastStep 63: the tenth chunk must end the field and may hold only bit 63.
      int b = readByte8();
      boolean more = (b & 0x80) != 0;
      int chunk = b & 0x7F;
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
      int b0 = readByte8();
      if ((b0 & 0x80) == 0) {
        return b0;
      }
      return readNaturalWord64BitsMulti(b0);
    }

    private long readNaturalWord64BitsMulti(int b0) {
      long low = b0 & 0x7F; // chunk 0; chunks 1..8 follow
      for (int i = 1; i < 9; i++) {
        int b = readByte8();
        boolean more = (b & 0x80) != 0;
        long chunk = b & 0x7F;
        low |= chunk << (7 * i);
        if (!more) {
          return low; // < 2^63, never negative
        }
      }
      // lastStep 63: the tenth chunk must end the field and may hold only bit 63.
      int b = readByte8();
      boolean more = (b & 0x80) != 0;
      int chunk = b & 0x7F;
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
      if (!atByteBoundary()) {
        throw new IllegalArgumentException("flat: filler does not end on a byte boundary");
      }
      int pos = next - (accBits >>> 3);
      if (pos != buf.length) {
        throw new IllegalArgumentException(
            "flat: " + (buf.length - pos) + " trailing byte(s) after program");
      }
    }
  }

  // ---- Version --------------------------------------------------------------

  private static UplcAst.Version decodeVersion(FlatReader r) {
    BigInteger major = r.readNatural();
    BigInteger minor = r.readNatural();
    BigInteger patch = r.readNatural();
    r.versionMajor = major;
    r.versionMinor = minor;
    r.versionPatch = patch;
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

  private static final UplcAst.Name LAMBDA_PARAM = UplcAst.Name.deBruijn(0);
  private static final byte[] EMPTY_BYTES = new byte[0];

  /**
   * Call-stack recursion threshold before switching to the explicit-stack decoder {@link
   * #decodeTermDeep(FlatReader)}. 512 frames is well within any thread's call stack while keeping
   * all real on-chain scripts on the C2-friendly direct recursive descent fast path.
   */
  private static final int RECURSION_LIMIT = 512;

  /**
   * Decode one term, dispatching on its 4-bit tag. Uses direct recursive descent while {@code
   * r.termDepth < RECURSION_LIMIT} and switches to {@link #decodeTermDeep(FlatReader)} for deeply
   * nested inputs up to {@link #MAX_TERM_DEPTH}.
   */
  static UplcAst.Term decodeTerm(FlatReader r) {
    return decodeTermRec(r, r.termDepth);
  }

  private static UplcAst.Term decodeTermRec(FlatReader r, int depth) {
    if (depth >= RECURSION_LIMIT) {
      r.termDepth = depth;
      UplcAst.Term result = decodeTermDeep(r);
      r.termDepth = 0;
      return result;
    }
    // depth < RECURSION_LIMIT (512) < MAX_TERM_DEPTH (100_000), so nesting is bounded in a local
    // register without per-node heap writes to r.termDepth; leaves need no depth change at all.
    int tag = r.readTag4ForTerm();
    if (PROFILE) {
      UplcProfile.termTag(tag);
    }
    return switch (tag) {
      case 0 -> readVariable(r); // VAR
      case 1 -> new UplcAst.Term.Delay(decodeTermRec(r, depth + 1)); // DELAY
      case 2 -> new UplcAst.Term.Lambda(LAMBDA_PARAM, decodeTermRec(r, depth + 1)); // LAMBDA
      case 3 -> { // APPLY
        int nextDepth = depth + 1;
        UplcAst.Term fn = decodeTermRec(r, nextDepth);
        UplcAst.Term arg = decodeTermRec(r, nextDepth);
        yield new UplcAst.Term.Apply(fn, arg);
      }
      case 4 -> new UplcAst.Term.Constant(decodeConstant(r)); // CONST
      case 5 -> new UplcAst.Term.Force(decodeTermRec(r, depth + 1)); // FORCE
      case 6 -> UplcAst.Term.Error.INSTANCE; // ERROR
      case 7 -> UplcAst.Term.Builtin.of(decodeBuiltinIndex(r)); // BUILTIN
      case 8 -> decodeConstrTerm(r, depth + 1);
      case 9 -> decodeCaseTerm(r, depth + 1);
      default -> throw new IllegalArgumentException("flat: unknown term tag " + tag);
    };
  }

  private static UplcAst.Term decodeConstrTerm(FlatReader r, int nextDepth) {
    r.requireSumsOfProducts("constr");
    BigInteger constrTag = r.readNaturalWord64();
    if (r.readBit() == 0) {
      return finishConstr(r, constrTag, List.of());
    }
    List<UplcAst.Term> fields = new ArrayList<>();
    do {
      fields.add(decodeTermRec(r, nextDepth));
    } while (r.readBit() == 1);
    return finishConstr(r, constrTag, fields);
  }

  private static UplcAst.Term decodeCaseTerm(FlatReader r, int nextDepth) {
    r.requireSumsOfProducts("case");
    UplcAst.Term scrutinee = decodeTermRec(r, nextDepth);
    PositionalBranches branches = new PositionalBranches();
    int bTag = 0;
    while (r.readBit() == 1) {
      branches.add(new UplcAst.Term.Branch(bTag++, List.of(), decodeTermRec(r, nextDepth)));
    }
    return new UplcAst.Term.Case(scrutinee, branches);
  }

  /**
   * Explicit-stack fallback for {@link #decodeTerm(FlatReader)} once {@code r.termDepth >=
   * RECURSION_LIMIT}, bounding Java call-stack depth while supporting nesting up to {@link
   * #MAX_TERM_DEPTH}.
   */
  private static UplcAst.Term decodeTermDeep(FlatReader r) {
    // Frame kinds: 1=DELAY, 2=LAMBDA, 30=APPLY(fn), 31=APPLY(arg), 5=FORCE,
    // 8=CONSTR(fields), 90=CASE(scrutinee), 91=CASE(branches)
    byte[] fk = new byte[64];
    Object[] fa = new Object[64];
    Object[] fb = new Object[64];
    int[] fc = new int[64];
    int sp = 0;
    UplcAst.Term value = null; // last completed term awaiting attachment; null ⇒ read a new head
    for (; ; ) {
      if (value == null) {
        // Start one term node: the depth guard fires here, exactly as before, before the tag read.
        r.enterTerm(); // U-1: bound nesting depth (fail closed before any StackOverflow)
        int tag;
        try {
          tag = r.readTag4();
        } catch (IllegalArgumentException e) {
          // End of stream in list context — malformed input
          throw new IllegalArgumentException("flat: unexpected end of stream in term list", e);
        }
        if (PROFILE) {
          UplcProfile.termTag(tag);
        }
        switch (tag) {
          case 0 -> { // VAR
            value = readVariable(r);
            r.exitTerm();
          }
          case 1, 2, 5 -> { // DELAY (1), LAMBDA (2), FORCE (5): one child follows
            if (sp == fk.length) {
              int n = fk.length << 1;
              fk = Arrays.copyOf(fk, n);
              fa = Arrays.copyOf(fa, n);
              fb = Arrays.copyOf(fb, n);
              fc = Arrays.copyOf(fc, n);
            }
            fk[sp++] = (byte) tag;
          }
          case 3 -> { // APPLY: function then argument follow
            if (sp == fk.length) {
              int n = fk.length << 1;
              fk = Arrays.copyOf(fk, n);
              fa = Arrays.copyOf(fa, n);
              fb = Arrays.copyOf(fb, n);
              fc = Arrays.copyOf(fc, n);
            }
            fk[sp++] = 30;
          }
          case 4 -> { // CONST
            value = new UplcAst.Term.Constant(decodeConstant(r));
            r.exitTerm();
          }
          case 6 -> { // ERROR
            value = UplcAst.Term.Error.INSTANCE;
            r.exitTerm();
          }
          case 7 -> { // BUILTIN
            value = UplcAst.Term.Builtin.of(decodeBuiltinIndex(r));
            r.exitTerm();
          }
          case 8 -> { // CONSTR
            r.requireSumsOfProducts("constr");
            // Word64, not a signed long: a tag in [2^63, 2^64) is legal upstream.
            BigInteger constrTag = r.readNaturalWord64();
            if (r.readBit() == 0) {
              r.exitTerm();
              value = finishConstr(r, constrTag, List.of());
            } else {
              if (sp == fk.length) {
                int n = fk.length << 1;
                fk = Arrays.copyOf(fk, n);
                fa = Arrays.copyOf(fa, n);
                fb = Arrays.copyOf(fb, n);
                fc = Arrays.copyOf(fc, n);
              }
              fk[sp] = 8;
              fa[sp] = constrTag;
              fb[sp] = new ArrayList<UplcAst.Term>();
              sp++;
            }
          }
          case 9 -> { // CASE
            r.requireSumsOfProducts("case");
            // Upstream `Flat`: Case arg cs = tag9 ‖ encode arg ‖ encode cs, where cs :: [Term] is
            // the ordinary cons-bit list (1‖term … 0) — exactly a Constr's field list, NOT a
            // length-prefixed or per-branch-tagged sequence. Branches are positional: branch i
            // handles constr tag i, so assign constrTag = list index (matching the textual parser
            // and the CEK's by-tag select).
            if (sp == fk.length) {
              int n = fk.length << 1;
              fk = Arrays.copyOf(fk, n);
              fa = Arrays.copyOf(fa, n);
              fb = Arrays.copyOf(fb, n);
              fc = Arrays.copyOf(fc, n);
            }
            fk[sp++] = 90;
          }
          default -> throw new IllegalArgumentException("flat: unknown term tag " + tag);
        }
        // A leaf completed above (value set); a composite pushed its frame (value still null, so
        // the next pass reads its first child). Never fall through to attach with no new value.
        continue;
      }
      if (sp == 0) {
        return value;
      }
      int top = sp - 1;
      switch (fk[top]) {
        case 1 -> { // DELAY: the one child just completed
          sp = top;
          r.exitTerm();
          value = new UplcAst.Term.Delay(value);
        }
        case 2 -> { // LAMBDA: the one child just completed
          sp = top;
          r.exitTerm();
          value = new UplcAst.Term.Lambda(LAMBDA_PARAM, value);
        }
        case 30 -> { // APPLY: function completed, now read argument
          fk[top] = 31;
          fa[top] = value;
          value = null;
        }
        case 31 -> { // APPLY: argument completed
          UplcAst.Term fn = (UplcAst.Term) fa[top];
          fa[top] = null;
          sp = top;
          r.exitTerm();
          value = new UplcAst.Term.Apply(fn, value);
        }
        case 5 -> { // FORCE: the one child just completed
          sp = top;
          r.exitTerm();
          value = new UplcAst.Term.Force(value);
        }
        case 8 -> { // CONSTR: one more field just completed
          @SuppressWarnings("unchecked")
          List<UplcAst.Term> fields = (List<UplcAst.Term>) fb[top];
          fields.add(value);
          if (r.readBit() == 1) {
            value = null;
          } else {
            BigInteger constrTag = (BigInteger) fa[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            r.exitTerm();
            value = finishConstr(r, constrTag, fields);
          }
        }
        case 90 -> { // CASE: scrutinee just completed
          PositionalBranches branches = new PositionalBranches();
          if (r.readBit() == 1) {
            fk[top] = 91;
            fa[top] = value;
            fb[top] = branches;
            fc[top] = 0;
            value = null;
          } else {
            sp = top;
            r.exitTerm();
            value = new UplcAst.Term.Case(value, branches);
          }
        }
        case 91 -> { // CASE: one more branch just completed
          PositionalBranches branches = (PositionalBranches) fb[top];
          int bTag = fc[top];
          fc[top] = bTag + 1;
          branches.add(new UplcAst.Term.Branch(bTag, List.of(), value));
          if (r.readBit() == 1) {
            value = null;
          } else {
            UplcAst.Term scrutinee = (UplcAst.Term) fa[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            r.exitTerm();
            value = new UplcAst.Term.Case(scrutinee, branches);
          }
        }
        default -> throw new AssertionError("unreachable term frame tag " + fk[top]);
      }
    }
  }

  /**
   * Assemble a decoded constr once its field list is complete, enforcing the van Rossem bound
   * exactly where the old decoder did — after the fields, before the node is returned.
   */
  private static UplcAst.Term finishConstr(
      FlatReader r, BigInteger constrTag, List<UplcAst.Term> fields) {
    if (r.ledgerDecodeBounds() && fields.size() > MAX_CONSTR_FIELDS) {
      throw new IllegalArgumentException(
          "flat: constr with "
              + fields.size()
              + " fields exceeds the maximum of "
              + MAX_CONSTR_FIELDS);
    }
    return new UplcAst.Term.Constr(constrTag, fields);
  }

  /**
   * Decode a variable's de Bruijn index. Upstream's Index is a Word64 (DeBruijn/Internal.hs:102,
   * decoded by dWord64): a wider value fails to decode (phase 1), a value above Integer.MAX_VALUE
   * decodes and is refused only by checkScope in phase 2 (Eval.hs:123-125). Never (int)-truncate it
   * into an unrelated in-range index (a determinism hazard, PLUTUS-2 / review C3): remember it,
   * keep decoding with a placeholder that is never returned, and let decodeProgram throw
   * FreeVariableException at the end. The primitive 64-bit read avoids a BigInteger per variable;
   * the range check is the same (an unsigned value >= 2^31 comes back as a negative long or above
   * MAX_VALUE).
   */
  private static UplcAst.Term readVariable(FlatReader r) {
    int b0 = r.readByte8();
    if ((b0 & 0x80) == 0) {
      return UplcAst.Term.Variable.ofDeBruijn(b0);
    }
    long idx = r.readNaturalWord64BitsMulti(b0);
    if (idx < 0 || idx > Integer.MAX_VALUE) {
      if (r.freeIndex == null) {
        r.freeIndex = "flat: de Bruijn variable index out of range: " + Long.toUnsignedString(idx);
      }
      return UplcAst.Term.Variable.ofDeBruijn(Integer.MAX_VALUE);
    }
    return UplcAst.Term.Variable.ofDeBruijn((int) idx);
  }

  // ---- Constant -------------------------------------------------------------

  // A constant is its type (the Plutus flat encoding of a `DefaultUni`: a list of 4-bit tags, a
  // pre-order traversal where tag 7 = type application) followed by the value. The type is kept:
  // a list constant carries its element type (UplcAst.Const.ProtoList), as upstream keeps the
  // decoded type with the value (`Some (ValueOf uni x)`, plutus-core
  // PlutusCore/FlatInstances.hs:153-161 at 1.67.0.0), so that `mkCons` can check its head.

  private static UplcAst.Const decodeConstant(FlatReader r) {
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof == null) {
      if (r.readBit() == 1) {
        int tag0 = r.readTag4();
        if (r.readBit() == 0) {
          r.typeTagLen = 1;
          return switch (tag0) {
            case 0 -> r.readZigzagConst();
            case 1 -> UplcAst.Const.ByteStringValue.fromOwnedBytes(readChunkedBytes(r));
            case 2 -> new UplcAst.Const.StringValue(utf8(readChunkedBytes(r)));
            case 3 -> UplcAst.Const.UnitValue.INSTANCE;
            case 4 -> UplcAst.Const.BoolValue.of(r.readBit() == 1);
            case 8 -> {
              byte[] d = readChunkedBytes(r);
              PlutusDataValidator.validateFlatConstant(d);
              yield UplcAst.Const.DataValue.fromOwnedEncoded(d);
            }
            case 13 -> decodeValue(r);
            default -> readGroundConst(r, (UplcAst.Type.Ground) parseSingleConstTypeTag(r, tag0));
          };
        }
        return decodeConstValue(r, decodeConstTypeAfterFirstTwo(r, tag0));
      }
      r.typeTagLen = 0;
      r.typeTagPos = 0;
      return decodeConstValue(r, parseConstType(r));
    }
    boolean timed = prof.timing;
    long t0 = timed ? System.nanoTime() : 0L;
    UplcAst.Type type = decodeConstType(r);
    if (timed) {
      prof.decodePhaseNs[UplcProfile.PHASE_CONSTANT_TYPE] += System.nanoTime() - t0;
      prof.decodePhaseCount[UplcProfile.PHASE_CONSTANT_TYPE]++;
    }
    UplcProfile.constTypeTags(r.typeTagLen);
    long t1 = timed ? System.nanoTime() : 0L;
    UplcAst.Const c = decodeConstValue(r, type);
    if (timed) {
      prof.decodePhaseNs[UplcProfile.PHASE_CONSTANT_VALUE] += System.nanoTime() - t1;
      prof.decodePhaseCount[UplcProfile.PHASE_CONSTANT_VALUE]++;
    }
    return c;
  }

  private static UplcAst.Type parseSingleConstTypeTag(FlatReader r, int tag0) {
    if (tag0 != 7) {
      return groundType(tag0);
    }
    r.typeTags[0] = tag0;
    r.typeTagPos = 0;
    return parseConstType(r);
  }

  private static UplcAst.Type decodeConstTypeAfterFirstTwo(FlatReader r, int tag0) {
    r.typeTags[0] = tag0;
    r.typeTags[1] = r.readTag4();
    r.typeTagLen = 2;
    while (r.readBit() == 1) {
      if (r.typeTagLen >= MAX_TERM_DEPTH) {
        throw new IllegalArgumentException(
            "flat: constant type tag list exceeds " + MAX_TERM_DEPTH);
      }
      if (r.typeTagLen == r.typeTags.length) {
        r.typeTags = Arrays.copyOf(r.typeTags, Math.min(r.typeTags.length * 2, MAX_TERM_DEPTH));
      }
      r.typeTags[r.typeTagLen++] = r.readTag4();
    }
    if (r.ledgerDecodeBounds() && r.typeTagLen > MAX_CONSTANT_TYPE_SIZE) {
      throw new IllegalArgumentException(
          "flat: constant type of size "
              + r.typeTagLen
              + " exceeds the maximum type header size of "
              + MAX_CONSTANT_TYPE_SIZE);
    }
    r.typeTagPos = 0;
    UplcAst.Type t = parseConstType(r);
    if (r.typeTagPos != r.typeTagLen) {
      throw new IllegalArgumentException("flat: trailing constant type tags");
    }
    return t;
  }

  /** Decode the constant type: a flat list (1-prefixed elements, 0-terminated) of 4-bit tags. */
  private static UplcAst.Type decodeConstType(FlatReader r) {
    // Fast path for single-tag ground types (Integer, ByteString, Data, Bool, Unit, String):
    // 1-bit 'more' + 4-bit tag + 0-bit terminator avoids array writes and parseConstType dispatch.
    if (r.readBit() == 0) {
      r.typeTagLen = 0;
      r.typeTagPos = 0;
      return parseConstType(r);
    }
    int tag0 = r.readTag4();
    if (r.readBit() == 0) {
      r.typeTagLen = 1;
      if (tag0 != 7) {
        return groundType(tag0);
      }
      r.typeTags[0] = tag0;
      r.typeTagPos = 0;
      return parseConstType(r);
    }
    r.typeTags[0] = tag0;
    r.typeTags[1] = r.readTag4();
    r.typeTagLen = 2;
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
      r.typeTags[r.typeTagLen++] = r.readTag4();
    }
    if (r.ledgerDecodeBounds() && r.typeTagLen > MAX_CONSTANT_TYPE_SIZE) {
      throw new IllegalArgumentException(
          "flat: constant type of size "
              + r.typeTagLen
              + " exceeds the maximum type header size of "
              + MAX_CONSTANT_TYPE_SIZE);
    }
    r.typeTagPos = 0;
    UplcAst.Type t = parseConstType(r);
    if (r.typeTagPos != r.typeTagLen) {
      throw new IllegalArgumentException("flat: trailing constant type tags");
    }
    return t;
  }

  /** Pending type applications while iteratively parsing one constant type. */
  private static final Object LIST_PENDING = new Object();

  private static final Object ARRAY_PENDING = new Object();

  private static final Object PAIR_PENDING = new Object();

  /**
   * Parse one type from the pre-order 4-bit tag list. Uses direct recursion for normal types
   * ({@code r.typeTagLen <= 64}) and switches to {@link #parseConstTypeDeep(FlatReader)} for deeply
   * nested ungated types.
   */
  private static UplcAst.Type parseConstType(FlatReader r) {
    if (r.typeTagLen > 64) {
      return parseConstTypeDeep(r);
    }
    return parseConstTypeRec(r);
  }

  private static UplcAst.Type parseConstTypeRec(FlatReader r) {
    int tag = nextTypeTag(r);
    if (tag != 7) {
      return groundType(tag);
    }
    int ctor = nextTypeTag(r);
    return switch (ctor) {
      case 5 -> new UplcAst.Type.ListOf(parseConstTypeRec(r));
      case 12 -> new UplcAst.Type.ArrayOf(parseConstTypeRec(r));
      case 7 -> {
        int pairTag = nextTypeTag(r);
        if (pairTag != 6) {
          throw new IllegalArgumentException("flat: expected pair tag 6 but got " + pairTag);
        }
        UplcAst.Type a = parseConstTypeRec(r);
        UplcAst.Type b = parseConstTypeRec(r);
        yield new UplcAst.Type.PairOf(a, b);
      }
      default ->
          throw new IllegalArgumentException("flat: unexpected type-application tag " + ctor);
    };
  }

  private static UplcAst.Type parseConstTypeDeep(FlatReader r) {
    int tag = nextTypeTag(r);
    if (tag != 7) {
      return groundType(tag);
    }
    ArrayDeque<Object> pending = new ArrayDeque<>();
    for (; ; ) {
      UplcAst.Type v;
      if (tag == 7) {
        // type application: (list a) = [7,5,a]; (pair a b) = [7,7,6,a,b]; (array a) = [7,12,a]
        int ctor = nextTypeTag(r);
        if (ctor == 5) {
          pending.push(LIST_PENDING);
        } else if (ctor == 12) {
          pending.push(ARRAY_PENDING);
        } else if (ctor == 7) {
          int pairTag = nextTypeTag(r);
          if (pairTag != 6) {
            throw new IllegalArgumentException("flat: expected pair tag 6 but got " + pairTag);
          }
          pending.push(PAIR_PENDING);
        } else {
          throw new IllegalArgumentException("flat: unexpected type-application tag " + ctor);
        }
        tag = nextTypeTag(r);
        continue;
      }
      v = groundType(tag);
      // Fold the completed operand through the pending applications.
      for (; ; ) {
        if (pending.isEmpty()) {
          return v;
        }
        Object top = pending.pop();
        if (top == LIST_PENDING) {
          v = new UplcAst.Type.ListOf(v);
        } else if (top == ARRAY_PENDING) {
          v = new UplcAst.Type.ArrayOf(v);
        } else if (top == PAIR_PENDING) {
          pending.push(v);
          tag = nextTypeTag(r);
          break;
        } else {
          v = new UplcAst.Type.PairOf((UplcAst.Type) top, v);
        }
      }
    }
  }

  /** One ground (non-applied) constant type tag. */
  private static UplcAst.Type groundType(int tag) {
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

  /**
   * One pending composite constant value on the explicit decode stack: a list/array gathering its
   * elements, or a pair awaiting its second half. Replaces one Java call-stack frame of the old
   * recursive value decoder.
   */
  private static final class ValueFrame {
    // 0 = list, 1 = array, 2 = pair.
    int kind;
    UplcAst.Type elem; // list/array element type, or the pair's second type
    List<UplcAst.Const> elems; // list/array elements decoded so far
    UplcAst.Const first; // pair first half, once decoded
    boolean needFirst; // pair only: first half not yet attached

    ValueFrame(int kind) {
      this.kind = kind;
    }
  }

  /**
   * Decode a constant value given its (already-decoded) type. Uses direct recursion when {@code
   * r.typeTagLen <= 64} (call-stack depth is bounded by type nesting depth {@code <= 32}) and
   * switches to {@link #decodeConstValueDeep(FlatReader, UplcAst.Type)} for deeply nested ungated
   * types.
   */
  private static UplcAst.Const decodeConstValue(FlatReader r, UplcAst.Type type) {
    if (type instanceof UplcAst.Type.Ground ground) {
      return readGroundConst(r, ground);
    }
    if (r.typeTagLen <= 64) {
      return decodeConstValueRec(r, type);
    }
    return decodeConstValueDeep(r, type);
  }

  private static UplcAst.Const decodeConstValueRec(FlatReader r, UplcAst.Type type) {
    return switch (type) {
      case UplcAst.Type.Ground ground -> readGroundConst(r, ground);
      case UplcAst.Type.PairOf(var a, var b) ->
          new UplcAst.Const.ProtoPair(decodeConstValueRec(r, a), decodeConstValueRec(r, b));
      case UplcAst.Type.ListOf(var elem) -> {
        List<UplcAst.Const> elems = new ArrayList<>();
        while (r.readBit() == 1) {
          elems.add(decodeConstValueRec(r, elem));
        }
        yield new UplcAst.Const.ProtoList(elem, Builtins.DroppedHeadList.wrapRoot(elems));
      }
      case UplcAst.Type.ArrayOf(var elem) -> {
        List<UplcAst.Const> elems = new ArrayList<>();
        while (r.readBit() == 1) {
          elems.add(decodeConstValueRec(r, elem));
        }
        yield new UplcAst.Const.ProtoArray(elem, elems);
      }
    };
  }

  private static UplcAst.Const decodeConstValueDeep(FlatReader r, UplcAst.Type type) {
    if (type instanceof UplcAst.Type.Ground ground) {
      return readGroundConst(r, ground);
    }
    ArrayDeque<ValueFrame> stack = new ArrayDeque<>();
    UplcAst.Type current = type;
    UplcAst.Const value = null; // last completed value awaiting attachment; null ⇒ start a value
    for (; ; ) {
      if (value == null) {
        if (current instanceof UplcAst.Type.Ground ground) {
          value = readGroundConst(r, ground);
          continue;
        }
        if (current instanceof UplcAst.Type.PairOf(var a, var b)) {
          ValueFrame f = new ValueFrame(2);
          f.elem = b;
          f.needFirst = true;
          stack.push(f);
          current = a;
          continue;
        }
        // List and array keep the element type they were decoded with, also when they have no
        // elements: the frame carries it, and the empty case builds the typed empty below.
        ValueFrame f = new ValueFrame(current instanceof UplcAst.Type.ArrayOf ? 1 : 0);
        UplcAst.Type elem =
            current instanceof UplcAst.Type.ArrayOf(var ae)
                ? ae
                : ((UplcAst.Type.ListOf) current).element();
        f.elem = elem;
        f.elems = new ArrayList<>();
        stack.push(f);
        if (r.readBit() == 1) {
          current = elem;
        } else {
          stack.pop();
          value = finishConstList(f);
        }
        continue;
      }
      if (stack.isEmpty()) {
        return value;
      }
      ValueFrame top = stack.peek();
      if (top.kind == 2) {
        if (top.needFirst) {
          top.first = value;
          top.needFirst = false;
          value = null;
          current = top.elem;
        } else {
          stack.pop();
          value = new UplcAst.Const.ProtoPair(top.first, value);
        }
      } else {
        top.elems.add(value);
        if (r.readBit() == 1) {
          value = null;
          current = top.elem;
        } else {
          stack.pop();
          value = finishConstList(top);
        }
      }
    }
  }

  /** Assemble a decoded list/array once its element list is complete. */
  private static UplcAst.Const finishConstList(ValueFrame f) {
    return f.kind == 1
        ? new UplcAst.Const.ProtoArray(f.elem, f.elems)
        : new UplcAst.Const.ProtoList(f.elem, Builtins.DroppedHeadList.wrapRoot(f.elems));
  }

  /** Decode one ground-typed constant value (no nesting: no call-stack recursion here). */
  private static UplcAst.Const readGroundConst(FlatReader r, UplcAst.Type.Ground ground) {
    // Profiled runs delegate to the cold twin below so this hot method stays under C2's
    // FreqInlineSize.
    if (PROFILE) {
      return readGroundConstProfiled(r, ground);
    }
    return switch (ground) {
      case INTEGER -> r.readZigzagConst();
      case BYTESTRING -> UplcAst.Const.ByteStringValue.fromOwnedBytes(readChunkedBytes(r));
      case STRING -> new UplcAst.Const.StringValue(utf8(readChunkedBytes(r)));
      case UNIT -> UplcAst.Const.UnitValue.INSTANCE;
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
        // d is freshly allocated by readChunkedBytes: adopt it instead of cloning again.
        yield UplcAst.Const.DataValue.fromOwnedEncoded(d); // CBOR bytes (P1: chunking normalized)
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
  }

  /**
   * Cold profiled twin of {@link #readGroundConst}: the same constant decoding with ground-kind and
   * data-payload attribution. Never on the hot path.
   */
  private static UplcAst.Const readGroundConstProfiled(FlatReader r, UplcAst.Type.Ground ground) {
    UplcProfile.groundConst(groundKind(ground));
    return switch (ground) {
      case INTEGER -> r.readZigzagConst();
      case BYTESTRING -> UplcAst.Const.ByteStringValue.fromOwnedBytes(readChunkedBytes(r));
      case STRING -> new UplcAst.Const.StringValue(utf8(readChunkedBytes(r)));
      case UNIT -> UplcAst.Const.UnitValue.INSTANCE;
      case BOOL -> UplcAst.Const.BoolValue.of(r.readBit() == 1);
      case DATA -> {
        byte[] d = readChunkedBytes(r);
        UplcProfile.Collector prof = UplcProfile.current();
        if (prof != null) {
          prof.dataPayloadBytes += d.length;
        }
        if (prof != null && prof.timing) {
          long t0 = System.nanoTime();
          try {
            PlutusDataValidator.validateFlatConstant(d);
          } finally {
            prof.decodePhaseNs[UplcProfile.PHASE_DATA_VALIDATION] += System.nanoTime() - t0;
            prof.decodePhaseCount[UplcProfile.PHASE_DATA_VALIDATION]++;
          }
        } else {
          PlutusDataValidator.validateFlatConstant(d);
        }
        // d is freshly allocated by readChunkedBytes: adopt it instead of cloning again.
        yield UplcAst.Const.DataValue.fromOwnedEncoded(d); // CBOR bytes (P1: chunking normalized)
      }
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
  }

  /** Phase 1 profiling index for {@link UplcAst.Type.Ground}: the {@code groundConsts} slot. */
  private static int groundKind(UplcAst.Type.Ground ground) {
    return switch (ground) {
      case INTEGER -> 0;
      case BYTESTRING -> 1;
      case STRING -> 2;
      case UNIT -> 3;
      case BOOL -> 4;
      case DATA -> 5;
      case BLS12_381_G1_ELEMENT -> 6;
      case BLS12_381_G2_ELEMENT -> 7;
      case BLS12_381_ML_RESULT -> 8;
      case VALUE -> 9;
    };
  }

  /**
   * Read a byte string: align to the next byte boundary, then a sequence of blocks — each a 1-byte
   * length (0–255) followed by that many bytes — terminated by a zero-length block. Used for
   * bytestring / string / data values (BLS elements have no flat literal form — their decode
   * refuses, matching upstream plutus).
   */
  /**
   * Timed wrapper for Phase 1 profiling: attributes chunk assembly to {@code PHASE_CHUNK_ASSEMBLY}
   * in timing mode, passing counts through in both modes.
   */
  private static byte[] readChunkedBytes(FlatReader r) {
    UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof == null || !prof.timing) {
      return readChunkedBytesBody(r);
    }
    long t0 = System.nanoTime();
    try {
      return readChunkedBytesBody(r);
    } finally {
      prof.decodePhaseNs[UplcProfile.PHASE_CHUNK_ASSEMBLY] += System.nanoTime() - t0;
      prof.decodePhaseCount[UplcProfile.PHASE_CHUNK_ASSEMBLY]++;
    }
  }

  private static byte[] readChunkedBytesBody(FlatReader r) {
    // P-FLAT: the pre-alignment is a real filler (dByteString = dFiller >> dByteString_), and the
    // chunks must then start on a byte boundary (Decoder/Prim.hs getChunksInfo: "usedBits /= 0").
    r.readFiller();
    if (!r.atByteBoundary()) {
      throw new IllegalArgumentException("flat: byte string does not start on a byte boundary");
    }
    // Aligned raw-byte section: flush the accumulator, drive a local byte cursor, and resume
    // bit reading just past the terminating zero-length block on every successful return.
    int pos = r.alignedBytePosAndFlush();
    // Fast paths: an empty string allocates nothing but the result, and a single-chunk string is
    // sliced out directly — the ByteArrayOutputStream is only for genuinely chunked values.
    if (pos >= r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string block length");
    }
    int firstLen = r.buf[pos++] & 0xFF;
    if (firstLen == 0) {
      r.resumeAtByte(pos);
      if (PROFILE) {
        UplcProfile.chunkPath(0, 0);
      }
      return EMPTY_BYTES;
    }
    if (pos + firstLen > r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string chunk");
    }
    int firstStart = pos;
    pos += firstLen;
    if (pos >= r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string block length");
    }
    int secondLen = r.buf[pos++] & 0xFF;
    if (secondLen == 0) {
      r.resumeAtByte(pos);
      if (PROFILE) {
        UplcProfile.chunkPath(1, firstLen);
      }
      return java.util.Arrays.copyOfRange(r.buf, firstStart, firstStart + firstLen);
    }
    // Two-pass exact-size multi-chunk decode: scan the chunk lengths first (validating bounds as
    // the stream would), then copy each chunk once into a single exact array — no growable buffer.
    int scanPos = pos;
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
    int copyPos = pos;
    len = secondLen;
    while (len != 0) {
      System.arraycopy(r.buf, copyPos, out, dst, len);
      copyPos += len;
      dst += len;
      len = r.buf[copyPos++] & 0xFF;
    }
    r.resumeAtByte(scanPos);
    if (PROFILE) {
      UplcProfile.chunkPath(2, total);
    }
    return out;
  }

  /**
   * P-FLAT: decode a {@code string} constant's UTF-8, failing on malformed input as the pinned
   * decoder does ({@code PlutusCore/Flat/Decoder/Strict.hs dUTF8}: {@code decodeUtf8'} → {@code
   * fail}) instead of substituting U+FFFD.
   */
  private static String utf8(byte[] bytes) {
    // Profiled runs delegate to the cold twin below. The plain conversion itself lives in
    // utf8Body (shared, C2-inlined at every call site) so this dispatch stays tiny.
    if (PROFILE) {
      return utf8Profiled(bytes);
    }
    return utf8Body(bytes);
  }

  /**
   * Plain strict-UTF-8 conversion shared by the hot and profiled paths: a small method C2 inlines
   * everywhere, keeping the {@link #utf8} dispatch under MaxInlineSize.
   */
  private static String utf8Body(byte[] bytes) {
    try {
      return Builtins.STRICT_UTF8_DECODER.get().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    } catch (java.nio.charset.CharacterCodingException e) {
      throw new IllegalArgumentException("flat: string constant is not valid UTF-8", e);
    }
  }

  /**
   * Cold profiled twin of {@link #utf8}: the same strict conversion with byte-count and phase
   * attribution. Never on the hot path.
   */
  private static String utf8Profiled(byte[] bytes) {
    UplcProfile.Collector prof = UplcProfile.current();
    if (prof != null) {
      prof.utf8Bytes += bytes.length;
    }
    if (prof == null || !prof.timing) {
      return utf8Body(bytes);
    }
    long t0 = System.nanoTime();
    try {
      return utf8Body(bytes);
    } finally {
      prof.decodePhaseNs[UplcProfile.PHASE_UTF8] += System.nanoTime() - t0;
      prof.decodePhaseCount[UplcProfile.PHASE_UTF8]++;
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

  /**
   * Batch 7 (plutus {@code Versions.hs batch7}): {@code MultiIndexArray}, {@code Policies}, {@code
   * AssetCount}, {@code KeepPolicies}, {@code DropPolicies} (tags 101-105). Upstream enables them
   * only from the Dijkstra protocol version: in plutus 1.71.0.0 they sit at {@code futurePV}
   * ("implemented but not yet approved for release in any protocol version"), in 1.73.0.0 at {@code
   * dijkstraPV}. A pre-1.73 release therefore rejects these tags at deserialisation at every
   * protocol version, so the decoder must too — otherwise a {@code isValid=false} transaction
   * naming one would be phase-2-valid for bean and phase-1-invalid upstream.
   */
  private static final EnumSet<UplcAst.BuiltinFunction> BATCH_7 =
      java.util.EnumSet.of(
          UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY,
          UplcAst.BuiltinFunction.POLICIES,
          UplcAst.BuiltinFunction.ASSET_COUNT,
          UplcAst.BuiltinFunction.KEEP_POLICIES,
          UplcAst.BuiltinFunction.DROP_POLICIES);

  /**
   * Whether builtin {@code fn} may decode for {@code language} at {@code protocolMajor} under
   * {@code rules}: the language's introducing protocol version from {@link BuiltinAvailability},
   * plus the batch-7 release gate (a pre-1.73 release keeps the batch at {@code futurePV}, so it
   * rejects those tags at every protocol version). This is the {@code decodeBuiltinIndex} gate
   * below, factored out so the phase-2 test gate ({@code NdcUplcRunner}) asks the same question.
   */
  static boolean builtinAdmitted(
      UplcAst.BuiltinFunction fn,
      CostModelParamOrder.PlutusLanguage language,
      int protocolMajor,
      PlutusRules rules) {
    if (BATCH_7.contains(fn) && rules != PlutusRules.DIJKSTRA_1_73) {
      return false;
    }
    return BuiltinAvailability.isAvailable(fn, language, protocolMajor);
  }

  private static UplcAst.BuiltinFunction decodeBuiltinIndex(FlatReader r) {
    // Builtins: exactly 7 bits, no escape. Upstream plutus-core decodes the tag with
    // `decodeBuiltin = dBEBits8 builtinTagWidth` (`builtinTagWidth = 7`), so tag 127 is a decode
    // failure there — while the removed `127 + r.readNaturalLong()` escape additionally overflowed
    // signed 64-bit `long` (a 63-bit natural `N = 2^63 - 127 + k` wrapped to `Long.MIN_VALUE + k`
    // and narrowed to a valid index `k`). Resolve the raw 7-bit tag directly.
    int tag = r.readBits7();
    // U-3: reject a builtin tag that is not a canonical DefaultFun at DECODE (cardano-node rejects
    // an unknown/unavailable builtin tag at script deserialization). This throws for the
    // non-canonical sentinel-tagged *_AGGREGATE helpers (≥200) and any unassigned tag, so a flat
    // script can never run an uncosted, network-rejected builtin.
    UplcAst.BuiltinFunction fn = UplcAst.BuiltinFunction.byIndex(tag);
    // A-MED-26: a canonical tag is not enough — the builtin must also be ENABLED for this script's
    // Plutus ledger language at this protocol version. cardano-node checks exactly this inside
    // script deserialisation (PlutusLedgerApi.Common.SerialisedScript.scriptCBORDecoder's
    // `checkBuiltin` over `builtinsAvailableIn ll pv`), making it a PHASE-1 rejection: a PlutusV1
    // script naming serialiseData (batch 2, PlutusV1-only from PV11) or a BLS builtin never reaches
    // evaluation on the network at all. Ungated, bean decoded and evaluated such a script and could
    // report the transaction VALID. The gate is one array load into the reader's precomputed
    // language row (the introducing protocol version, MAX_VALUE when never): exactly
    // BuiltinAvailability.isAvailable's comparison, without the EnumMap lookup per builtin node.
    if (r.language != null && !builtinAdmitted(fn, r.language, r.protocolMajor, r.plutusRules)) {
      // A null rules can only happen with a null language, which never reaches this gate, so the
      // rules comparison inside builtinAdmitted is fail-closed.
      throw new IllegalArgumentException(
          "flat: builtin "
              + fn
              + " (tag "
              + tag
              + ") is not available in language "
              + r.language
              + " at protocol version "
              + r.protocolMajor);
    }
    return fn;
  }

  // ---- Term list ------------------------------------------------------------
  //
  // Constr field lists and case branch lists decode inline in the iterative term driver above
  // (TermFrame kinds 8 and 9): the cons-bit loop (1‖term … 0) reads each "more" bit and child
  // term in stream order, exactly as the old decodeTermList/decodeCaseBranches did. Branches keep
  // their positional constr tag (branch {@code i} handles constr tag {@code i}).

  /**
   * The positional case-branch list: branch {@code i} handles constr tag {@code i}. Kept as a named
   * type so decoded {@link UplcAst.Term.Case} branches carry the same runtime type as before.
   */
  static final class PositionalBranches extends ArrayList<UplcAst.Term.Branch> {}
}
