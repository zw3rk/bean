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

/**
 * Phase 1 (Wave 9) instrumentation for the {@code plutus-uplc} evaluator.
 *
 * <p>Package-private, thread-confined profiling collector. Every instrumented class guards its
 * hooks with its own {@code private static final boolean PROFILE =
 * Boolean.getBoolean("cardano.bean.uplc.profile")}, so with the property absent all hooks compile
 * to a single predictable-false branch that the JIT eliminates. The secondary mode property is
 * {@code cardano.bean.uplc.profile.mode}: {@code counts} (default, exact event counts and
 * histograms) or {@code timing} (decoder phase timings plus reproducible per-(builtin, route)
 * pseudorandom sampling — {@code 1/2^shift} draws, density via {@code
 * cardano.bean.uplc.profile.sampleShift}, default 6 — of builtin argument preparation, charge,
 * denotation and result-wrapping timings).
 *
 * <p>Usage contract (per Astra Phase 1 spec): install/reset/snapshot on the outer {@link DeepStack}
 * worker that runs the benchmark window — never on the initiating main thread. Windows are
 * separated by script, loop ({@code eval}/{@code d3}) and repetition; the collector is removed in a
 * {@code finally}. No shared counter arrays, no atomics, no locks, no logging, no string building,
 * no value retention. Snapshots hold primitives only.
 *
 * <p>Timing-mode sampling is reproducible and independent per (builtin, route): the sampling
 * decision for the n-th call of a (builtin, route) pair is the low {@code sampleShift} bits of a
 * SplitMix64 diffusion of ({@link #SAMPLE_SEED}, builtin ordinal, route, n). A shared periodic
 * counter aliased sparse builtins (e.g. 480 {@code UN_I_DATA} calls with zero samples); per-pair
 * hashing cannot. One decision gates all four phase timers of that call together: argument
 * preparation, charge, denotation and result wrapping.
 */
final class UplcProfile {

  private UplcProfile() {}

  /** Mirrors the per-class {@code PROFILE} flag so tests can detect the active configuration. */
  static final boolean ENABLED = Boolean.getBoolean("cardano.bean.uplc.profile");

  // ── Index spaces ──────────────────────────────────────────────────────────

  /** Term dispatch slots: Var, Lambda, Apply, Constant, Builtin, Delay, Force, Constr, Case. */
  static final int TERM_VAR = 0;

  static final int TERM_LAMBDA = 1;
  static final int TERM_APPLY = 2;
  static final int TERM_CONSTANT = 3;
  static final int TERM_BUILTIN = 4;
  static final int TERM_DELAY = 5;
  static final int TERM_FORCE = 6;
  static final int TERM_CONSTR = 7;
  static final int TERM_CASE = 8;
  static final int TERM_ERROR = 9;
  static final int TERM_COUNT = 10;

  /** Frame dispatch slots in {@code FK_*} numeric order (1..8). */
  static final int FRAME_COUNT = 8;

  /** Saturated-builtin routes. */
  static final int ROUTE_PREFIX1 = 0;

  static final int ROUTE_PREFIX2 = 1;
  static final int ROUTE_PREFIX3 = 2;
  static final int ROUTE_PREFIX4PLUS = 3;
  static final int ROUTE_DIRECT2 = 4;
  static final int ROUTE_FUSED_CHOICE = 5;
  static final int ROUTE_COUNT = 6;

  /** Container-cache operations. */
  static final int CBOR_UNCONSTR = 0;

  static final int CBOR_UNMAP = 1;
  static final int CBOR_UNLIST = 2;
  static final int CBOR_OP_COUNT = 3;

  /** Deferred-multiplication routes. */
  static final int DEFER_ZERO = 0;

  static final int DEFER_IDENTITY = 1;
  static final int DEFER_EAGER = 2;
  static final int DEFER_CREATED = 3;
  static final int DEFER_LSB_OVERFLOW = 4;
  static final int DEFER_AMBIGUOUS = 5;
  static final int DEFER_BITLEN_OVERFLOW = 6;
  static final int DEFER_ROUTE_COUNT = 7;

  /** Fusion-rejection reasons for the choice/builtin2 probes. */
  static final int REJECT_SLOW_OR_TRACE = 0;

  static final int REJECT_FRAME = 1;
  static final int REJECT_ARITY = 2;
  static final int REJECT_PREFIX = 3;
  static final int REJECT_FORCES = 4;
  static final int REJECT_SPECIAL = 5;
  static final int REJECT_LEAF_KIND = 6;
  static final int REJECT_STACK_SHORT = 7;
  static final int REJECT_COUNT = 8;

  /** Decoder phases (inclusive nanoseconds, counts). */
  static final int PHASE_VERSION = 0;

  static final int PHASE_CONSTANT_TYPE = 1;
  static final int PHASE_CONSTANT_VALUE = 2;
  static final int PHASE_DATA_VALIDATION = 3;
  static final int PHASE_UTF8 = 4;
  static final int PHASE_CHUNK_ASSEMBLY = 5;
  static final int PHASE_END_VALIDATION = 6;
  static final int PHASE_COUNT = 7;

  /** Environment index buckets: 1, 2, 3, 4, 5-8, 9-16, 17-32, >32 (invalid separate). */
  static int indexBucket(int ix) {
    if (ix <= 1) {
      return 0;
    }
    if (ix == 2) {
      return 1;
    }
    if (ix == 3) {
      return 2;
    }
    if (ix == 4) {
      return 3;
    }
    if (ix <= 8) {
      return 4;
    }
    if (ix <= 16) {
      return 5;
    }
    return ix <= 32 ? 6 : 7;
  }

  static int routeForPrefixTotal(int total) {
    if (total <= 1) {
      return ROUTE_PREFIX1;
    }
    if (total == 2) {
      return ROUTE_PREFIX2;
    }
    return total == 3 ? ROUTE_PREFIX3 : ROUTE_PREFIX4PLUS;
  }

  // ── Collector ─────────────────────────────────────────────────────────────

  /**
   * Fixed sampling seed, recorded in every timing export so a sample set is reproducible from the
   * (builtin, route, occurrence) triple alone.
   */
  static final long SAMPLE_SEED = 0x9E3779B97F4A7C15L;

  /** Default sampling density: one timing sample per {@code 1 << 6} = 64 calls. */
  static final int DEFAULT_SAMPLE_SHIFT = 6;

  /** System property overriding the sampling density ({@code 1}..{@code 30}, default 6). */
  static int sampleShift() {
    int shift = DEFAULT_SAMPLE_SHIFT;
    try {
      shift = Integer.parseInt(System.getProperty("cardano.bean.uplc.profile.sampleShift", "6"));
    } catch (NumberFormatException e) {
      shift = DEFAULT_SAMPLE_SHIFT;
    }
    return Math.min(30, Math.max(1, shift));
  }

  /**
   * Reproducible per-(builtin, route) sampling draw: SplitMix64 diffusion of the seed, pair and
   * 1-based occurrence index. Uniform in the low bits, so masking with {@code (1 << shift) - 1}
   * samples at {@code 1/2^shift} independently for every pair.
   */
  static boolean sampleDraw(int ord, int route, long occurrence, int shift) {
    long z =
        SAMPLE_SEED
            + occurrence * 0xBF58476D1CE4E5B9L
            + (ord * 31L + route + 1) * 0x94D049BB133111EBL;
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    z ^= z >>> 31;
    return (z & ((1L << shift) - 1)) == 0;
  }

  /** One thread-confined measurement window. All fields are plain longs, no allocation. */
  static final class Collector {
    final boolean timing;
    final int sampleShift;

    // CEK dispatch.
    final long[] termDispatch = new long[TERM_COUNT];
    final long[] frameDispatch = new long[FRAME_COUNT];

    // Evaluation outcomes.
    long evalStarted;
    long evalSucceeded;
    long evalFailed;
    long evalFailedBudget;
    long evalFailedOther;

    // Fusion events.
    long applySpineUnrolled;
    long applyLambdaLeaf;
    long applyLambdaNonleaf;
    long applyHeadVar;
    long applyHeadBuiltin;
    long applyHeadForceBuiltin;
    long applyHeadDoubleForceBuiltin;
    long forceVariableDelay;
    long forceLiteralDelay;
    long forceBuiltin;
    long forceDoubleBuiltin;
    long lambdaApplyFunLeaf;
    long lambdaApplyFunNonleaf;
    long lambdaAppValue;
    long choiceFused;
    long builtin2DirectLeaf;
    long builtin2ContinuationLeaf;
    long builtin2NonleafFrame;
    final long[] fusionReject = new long[REJECT_COUNT];

    // Stack / scratch.
    long stackMaxDepth;
    long stackGrowEvents;
    long stackCopiedSlots;
    long scratchReused;
    long scratchReentrant;

    // Environments.
    long envConstructed;
    final long[] envDepthHist = new long[8];
    final long[] lookupCalls = new long[2];
    final long[] lookupInvalid = new long[2];
    final long[][] lookupIndexHist = new long[2][8];
    final long[] lookupHops = new long[2];
    final long[] lookupJumpHops = new long[2];
    final long[] lookupMaxHops = new long[2];

    // Applications and constants.
    long[][] builtinAppArity;
    final long[] builtinArgsFromList = new long[8];
    final long[] builtinArgsAppendFrom = new long[8];
    long builtinArgsMoreArrays;
    long builtinArgsMoreSlots;
    long builtinArgsMoreCopied;
    long saturatedArgsConstructed;
    long consListConstructed;
    long consListMaterialized;
    long consListMaterializedElements;
    long consListMaterializeCached;
    long droppedHeadListConstructed;
    long tailCacheHit;
    long tailCacheMiss;
    long conHits;
    long conMisses;
    long conIntCacheHits;

    // Per-builtin calls and sampled timings.
    final long[] builtinCalls;
    final long[][] builtinRoute;
    final long[] builtinChargeStarted;
    final long[] builtinChargeSucceeded;
    final long[] builtinDenotationStarted;
    final long[] builtinDenotationSucceeded;
    final long[] builtinFailedValidation;
    final long[] builtinFailedCharge;
    final long[] builtinFailedDenotation;
    final long[] builtinFailedWrap;
    final long[] builtinChargeNs;
    final long[] builtinChargeSamples;
    final long[] builtinDenotationNs;
    final long[] builtinDenotationSamples;
    final long[] builtinArgPrepNs;
    final long[] builtinArgPrepSamples;
    final long[] builtinWrapNs;
    final long[] builtinWrapSamples;

    // CBOR caches.
    final long[] containerReq = new long[CBOR_OP_COUNT];
    final long[] containerPrimaryHit = new long[CBOR_OP_COUNT];
    final long[] containerSecondaryHit = new long[CBOR_OP_COUNT];
    final long[] containerMiss = new long[CBOR_OP_COUNT];
    final long[] containerTypeReject = new long[CBOR_OP_COUNT];
    final long[] containerChildBytes = new long[CBOR_OP_COUNT];
    long containerInsert;
    long containerDisplace;
    final long[] leafReq = new long[2];
    final long[] leafHit = new long[2];
    final long[] leafMiss = new long[2];
    final long[] leafStore = new long[2];
    long leafSeeded;
    long sizeReq;
    long sizeHit;
    long sizeMiss;
    long sizeStore;
    long sizeSeeded;

    // Deferred integers.
    final long[] deferRoute = new long[DEFER_ROUTE_COUNT];
    final long[] deferResultBits = new long[8];
    long deferRegistryLookup;
    long deferRegistryHit;
    long deferMaterializeReq;
    long deferMaterializeCached;
    long deferMaterializeActual;
    long deferCompareShortcut;
    long deferCompareForced;
    long deferEqualsShortcut;
    long deferEqualsForced;

    // Decoder.
    long decodeReq;
    long decodeOk;
    long decodeFail;
    long decodeInputBytes;
    long decodeTotalNs;
    final long[] decodePhaseNs = new long[PHASE_COUNT];
    final long[] decodePhaseCount = new long[PHASE_COUNT];
    final long[] termTags = new long[16];
    long constTypeTagTotal;
    final long[] groundConsts = new long[10];
    final long[] chunkPaths = new long[3];
    long chunkBytes;
    long dataPayloadBytes;
    long utf8Bytes;

    Collector(boolean timing, int builtins) {
      this.timing = timing;
      this.sampleShift = sampleShift();
      this.builtinCalls = new long[builtins];
      this.builtinRoute = new long[builtins][ROUTE_COUNT];
      this.builtinChargeStarted = new long[builtins];
      this.builtinChargeSucceeded = new long[builtins];
      this.builtinDenotationStarted = new long[builtins];
      this.builtinDenotationSucceeded = new long[builtins];
      this.builtinFailedValidation = new long[builtins];
      this.builtinFailedCharge = new long[builtins];
      this.builtinFailedDenotation = new long[builtins];
      this.builtinFailedWrap = new long[builtins];
      this.builtinChargeNs = new long[builtins];
      this.builtinChargeSamples = new long[builtins];
      this.builtinDenotationNs = new long[builtins];
      this.builtinDenotationSamples = new long[builtins];
      this.builtinArgPrepNs = new long[builtins];
      this.builtinArgPrepSamples = new long[builtins];
      this.builtinWrapNs = new long[builtins];
      this.builtinWrapSamples = new long[builtins];
      this.builtinAppArity = new long[builtins][7];
    }

    /**
     * Reproducible sampling decision for one call of {@code (ord, route)}, timing mode only. The
     * caller must have incremented {@code builtinRoute[ord][route]} first; that post-increment
     * count is the 1-based occurrence index, so sparse pairs can no longer alias onto the same
     * shared periodic positions.
     */
    boolean nextSampled(int ord, int route) {
      return timing && sampleDraw(ord, route, builtinRoute[ord][route], sampleShift);
    }

    void reset() {
      java.util.Arrays.fill(termDispatch, 0);
      java.util.Arrays.fill(frameDispatch, 0);
      evalStarted = 0;
      evalSucceeded = 0;
      evalFailed = 0;
      evalFailedBudget = 0;
      evalFailedOther = 0;
      applySpineUnrolled = 0;
      applyLambdaLeaf = 0;
      applyLambdaNonleaf = 0;
      applyHeadVar = 0;
      applyHeadBuiltin = 0;
      applyHeadForceBuiltin = 0;
      applyHeadDoubleForceBuiltin = 0;
      forceVariableDelay = 0;
      forceLiteralDelay = 0;
      forceBuiltin = 0;
      forceDoubleBuiltin = 0;
      lambdaApplyFunLeaf = 0;
      lambdaApplyFunNonleaf = 0;
      lambdaAppValue = 0;
      choiceFused = 0;
      builtin2DirectLeaf = 0;
      builtin2ContinuationLeaf = 0;
      builtin2NonleafFrame = 0;
      java.util.Arrays.fill(fusionReject, 0);
      stackMaxDepth = 0;
      stackGrowEvents = 0;
      stackCopiedSlots = 0;
      scratchReused = 0;
      scratchReentrant = 0;
      envConstructed = 0;
      java.util.Arrays.fill(envDepthHist, 0);
      java.util.Arrays.fill(lookupCalls, 0);
      java.util.Arrays.fill(lookupInvalid, 0);
      for (long[] h : lookupIndexHist) {
        java.util.Arrays.fill(h, 0);
      }
      java.util.Arrays.fill(lookupHops, 0);
      java.util.Arrays.fill(lookupJumpHops, 0);
      java.util.Arrays.fill(lookupMaxHops, 0);
      for (long[] r : builtinAppArity) {
        java.util.Arrays.fill(r, 0);
      }
      java.util.Arrays.fill(builtinArgsFromList, 0);
      java.util.Arrays.fill(builtinArgsAppendFrom, 0);
      builtinArgsMoreArrays = 0;
      builtinArgsMoreSlots = 0;
      builtinArgsMoreCopied = 0;
      saturatedArgsConstructed = 0;
      consListConstructed = 0;
      consListMaterialized = 0;
      consListMaterializedElements = 0;
      consListMaterializeCached = 0;
      droppedHeadListConstructed = 0;
      tailCacheHit = 0;
      tailCacheMiss = 0;
      conHits = 0;
      conMisses = 0;
      conIntCacheHits = 0;
      java.util.Arrays.fill(builtinCalls, 0);
      for (long[] r : builtinRoute) {
        java.util.Arrays.fill(r, 0);
      }
      java.util.Arrays.fill(builtinChargeStarted, 0);
      java.util.Arrays.fill(builtinChargeSucceeded, 0);
      java.util.Arrays.fill(builtinDenotationStarted, 0);
      java.util.Arrays.fill(builtinDenotationSucceeded, 0);
      java.util.Arrays.fill(builtinFailedValidation, 0);
      java.util.Arrays.fill(builtinFailedCharge, 0);
      java.util.Arrays.fill(builtinFailedDenotation, 0);
      java.util.Arrays.fill(builtinFailedWrap, 0);
      java.util.Arrays.fill(builtinChargeNs, 0);
      java.util.Arrays.fill(builtinChargeSamples, 0);
      java.util.Arrays.fill(builtinDenotationNs, 0);
      java.util.Arrays.fill(builtinDenotationSamples, 0);
      java.util.Arrays.fill(builtinArgPrepNs, 0);
      java.util.Arrays.fill(builtinArgPrepSamples, 0);
      java.util.Arrays.fill(builtinWrapNs, 0);
      java.util.Arrays.fill(builtinWrapSamples, 0);
      java.util.Arrays.fill(containerReq, 0);
      java.util.Arrays.fill(containerPrimaryHit, 0);
      java.util.Arrays.fill(containerSecondaryHit, 0);
      java.util.Arrays.fill(containerMiss, 0);
      java.util.Arrays.fill(containerTypeReject, 0);
      java.util.Arrays.fill(containerChildBytes, 0);
      containerInsert = 0;
      containerDisplace = 0;
      java.util.Arrays.fill(leafReq, 0);
      java.util.Arrays.fill(leafHit, 0);
      java.util.Arrays.fill(leafMiss, 0);
      java.util.Arrays.fill(leafStore, 0);
      leafSeeded = 0;
      sizeReq = 0;
      sizeHit = 0;
      sizeMiss = 0;
      sizeStore = 0;
      sizeSeeded = 0;
      java.util.Arrays.fill(deferRoute, 0);
      java.util.Arrays.fill(deferResultBits, 0);
      deferRegistryLookup = 0;
      deferRegistryHit = 0;
      deferMaterializeReq = 0;
      deferMaterializeCached = 0;
      deferMaterializeActual = 0;
      deferCompareShortcut = 0;
      deferCompareForced = 0;
      deferEqualsShortcut = 0;
      deferEqualsForced = 0;
      decodeReq = 0;
      decodeOk = 0;
      decodeFail = 0;
      decodeInputBytes = 0;
      decodeTotalNs = 0;
      java.util.Arrays.fill(decodePhaseNs, 0);
      java.util.Arrays.fill(decodePhaseCount, 0);
      java.util.Arrays.fill(termTags, 0);
      constTypeTagTotal = 0;
      java.util.Arrays.fill(groundConsts, 0);
      java.util.Arrays.fill(chunkPaths, 0);
      chunkBytes = 0;
      dataPayloadBytes = 0;
      utf8Bytes = 0;
    }

    /** Merge another window's counters into this one (report aggregation). */
    void add(Collector o) {
      for (int i = 0; i < termDispatch.length; i++) {
        termDispatch[i] += o.termDispatch[i];
      }
      for (int i = 0; i < frameDispatch.length; i++) {
        frameDispatch[i] += o.frameDispatch[i];
      }
      evalStarted += o.evalStarted;
      evalSucceeded += o.evalSucceeded;
      evalFailed += o.evalFailed;
      evalFailedBudget += o.evalFailedBudget;
      evalFailedOther += o.evalFailedOther;
      applySpineUnrolled += o.applySpineUnrolled;
      applyLambdaLeaf += o.applyLambdaLeaf;
      applyLambdaNonleaf += o.applyLambdaNonleaf;
      applyHeadVar += o.applyHeadVar;
      applyHeadBuiltin += o.applyHeadBuiltin;
      applyHeadForceBuiltin += o.applyHeadForceBuiltin;
      applyHeadDoubleForceBuiltin += o.applyHeadDoubleForceBuiltin;
      forceVariableDelay += o.forceVariableDelay;
      forceLiteralDelay += o.forceLiteralDelay;
      forceBuiltin += o.forceBuiltin;
      forceDoubleBuiltin += o.forceDoubleBuiltin;
      lambdaApplyFunLeaf += o.lambdaApplyFunLeaf;
      lambdaApplyFunNonleaf += o.lambdaApplyFunNonleaf;
      lambdaAppValue += o.lambdaAppValue;
      choiceFused += o.choiceFused;
      builtin2DirectLeaf += o.builtin2DirectLeaf;
      builtin2ContinuationLeaf += o.builtin2ContinuationLeaf;
      builtin2NonleafFrame += o.builtin2NonleafFrame;
      for (int i = 0; i < fusionReject.length; i++) {
        fusionReject[i] += o.fusionReject[i];
      }
      stackMaxDepth = Math.max(stackMaxDepth, o.stackMaxDepth);
      stackGrowEvents += o.stackGrowEvents;
      stackCopiedSlots += o.stackCopiedSlots;
      scratchReused += o.scratchReused;
      scratchReentrant += o.scratchReentrant;
      envConstructed += o.envConstructed;
      for (int i = 0; i < envDepthHist.length; i++) {
        envDepthHist[i] += o.envDepthHist[i];
      }
      for (int i = 0; i < 2; i++) {
        lookupCalls[i] += o.lookupCalls[i];
        lookupInvalid[i] += o.lookupInvalid[i];
        lookupHops[i] += o.lookupHops[i];
        lookupJumpHops[i] += o.lookupJumpHops[i];
        lookupMaxHops[i] = Math.max(lookupMaxHops[i], o.lookupMaxHops[i]);
        for (int b = 0; b < 8; b++) {
          lookupIndexHist[i][b] += o.lookupIndexHist[i][b];
        }
      }
      int nb = Math.min(builtinAppArity.length, o.builtinAppArity.length);
      for (int i = 0; i < nb; i++) {
        for (int a = 0; a < 7; a++) {
          builtinAppArity[i][a] += o.builtinAppArity[i][a];
        }
        builtinCalls[i] += o.builtinCalls[i];
        for (int r = 0; r < ROUTE_COUNT; r++) {
          builtinRoute[i][r] += o.builtinRoute[i][r];
        }
        builtinChargeStarted[i] += o.builtinChargeStarted[i];
        builtinChargeSucceeded[i] += o.builtinChargeSucceeded[i];
        builtinDenotationStarted[i] += o.builtinDenotationStarted[i];
        builtinDenotationSucceeded[i] += o.builtinDenotationSucceeded[i];
        builtinFailedValidation[i] += o.builtinFailedValidation[i];
        builtinFailedCharge[i] += o.builtinFailedCharge[i];
        builtinFailedDenotation[i] += o.builtinFailedDenotation[i];
        builtinFailedWrap[i] += o.builtinFailedWrap[i];
        builtinChargeNs[i] += o.builtinChargeNs[i];
        builtinChargeSamples[i] += o.builtinChargeSamples[i];
        builtinDenotationNs[i] += o.builtinDenotationNs[i];
        builtinDenotationSamples[i] += o.builtinDenotationSamples[i];
        builtinArgPrepNs[i] += o.builtinArgPrepNs[i];
        builtinArgPrepSamples[i] += o.builtinArgPrepSamples[i];
        builtinWrapNs[i] += o.builtinWrapNs[i];
        builtinWrapSamples[i] += o.builtinWrapSamples[i];
      }
      for (int i = 0; i < builtinArgsFromList.length; i++) {
        builtinArgsFromList[i] += o.builtinArgsFromList[i];
        builtinArgsAppendFrom[i] += o.builtinArgsAppendFrom[i];
      }
      builtinArgsMoreArrays += o.builtinArgsMoreArrays;
      builtinArgsMoreSlots += o.builtinArgsMoreSlots;
      builtinArgsMoreCopied += o.builtinArgsMoreCopied;
      saturatedArgsConstructed += o.saturatedArgsConstructed;
      consListConstructed += o.consListConstructed;
      consListMaterialized += o.consListMaterialized;
      consListMaterializedElements += o.consListMaterializedElements;
      consListMaterializeCached += o.consListMaterializeCached;
      droppedHeadListConstructed += o.droppedHeadListConstructed;
      tailCacheHit += o.tailCacheHit;
      tailCacheMiss += o.tailCacheMiss;
      conHits += o.conHits;
      conMisses += o.conMisses;
      conIntCacheHits += o.conIntCacheHits;
      for (int i = 0; i < CBOR_OP_COUNT; i++) {
        containerReq[i] += o.containerReq[i];
        containerPrimaryHit[i] += o.containerPrimaryHit[i];
        containerSecondaryHit[i] += o.containerSecondaryHit[i];
        containerMiss[i] += o.containerMiss[i];
        containerTypeReject[i] += o.containerTypeReject[i];
        containerChildBytes[i] += o.containerChildBytes[i];
      }
      containerInsert += o.containerInsert;
      containerDisplace += o.containerDisplace;
      for (int i = 0; i < 2; i++) {
        leafReq[i] += o.leafReq[i];
        leafHit[i] += o.leafHit[i];
        leafMiss[i] += o.leafMiss[i];
        leafStore[i] += o.leafStore[i];
      }
      leafSeeded += o.leafSeeded;
      sizeReq += o.sizeReq;
      sizeHit += o.sizeHit;
      sizeMiss += o.sizeMiss;
      sizeStore += o.sizeStore;
      sizeSeeded += o.sizeSeeded;
      for (int i = 0; i < deferRoute.length; i++) {
        deferRoute[i] += o.deferRoute[i];
      }
      for (int i = 0; i < deferResultBits.length; i++) {
        deferResultBits[i] += o.deferResultBits[i];
      }
      deferRegistryLookup += o.deferRegistryLookup;
      deferRegistryHit += o.deferRegistryHit;
      deferMaterializeReq += o.deferMaterializeReq;
      deferMaterializeCached += o.deferMaterializeCached;
      deferMaterializeActual += o.deferMaterializeActual;
      deferCompareShortcut += o.deferCompareShortcut;
      deferCompareForced += o.deferCompareForced;
      deferEqualsShortcut += o.deferEqualsShortcut;
      deferEqualsForced += o.deferEqualsForced;
      decodeReq += o.decodeReq;
      decodeOk += o.decodeOk;
      decodeFail += o.decodeFail;
      decodeInputBytes += o.decodeInputBytes;
      decodeTotalNs += o.decodeTotalNs;
      for (int i = 0; i < PHASE_COUNT; i++) {
        decodePhaseNs[i] += o.decodePhaseNs[i];
        decodePhaseCount[i] += o.decodePhaseCount[i];
      }
      for (int i = 0; i < termTags.length; i++) {
        termTags[i] += o.termTags[i];
      }
      constTypeTagTotal += o.constTypeTagTotal;
      for (int i = 0; i < groundConsts.length; i++) {
        groundConsts[i] += o.groundConsts[i];
      }
      for (int i = 0; i < chunkPaths.length; i++) {
        chunkPaths[i] += o.chunkPaths[i];
      }
      chunkBytes += o.chunkBytes;
      dataPayloadBytes += o.dataPayloadBytes;
      utf8Bytes += o.utf8Bytes;
    }

    long totalTermDispatch() {
      long t = 0;
      for (long v : termDispatch) {
        t += v;
      }
      return t;
    }

    long totalFrameDispatch() {
      long t = 0;
      for (long v : frameDispatch) {
        t += v;
      }
      return t;
    }

    long totalBuiltinCalls() {
      long t = 0;
      for (long v : builtinCalls) {
        t += v;
      }
      return t;
    }
  }

  // ── Window management ───────────────────────────────────────────────────────

  private static final ThreadLocal<Collector> CURRENT = new ThreadLocal<>();

  /** Install a fresh window on this thread (the outer {@link DeepStack} worker). */
  static Collector install() {
    return install(System.getProperty("cardano.bean.uplc.profile.mode", "counts"));
  }

  static Collector install(String mode) {
    Collector c =
        new Collector("timing".equalsIgnoreCase(mode), UplcAst.BuiltinFunction.values().length);
    CURRENT.set(c);
    return c;
  }

  static void remove() {
    CURRENT.remove();
  }

  static Collector current() {
    return CURRENT.get();
  }

  // ── Hook entry points (every call site guards with {@code if (PROFILE)}) ───

  static void termDispatch(int kind) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.termDispatch[kind]++;
    }
  }

  static void frameDispatch(int kind) {
    Collector c = CURRENT.get();
    if (c != null && kind >= 1 && kind <= FRAME_COUNT) {
      c.frameDispatch[kind - 1]++;
    }
  }

  static void evalStarted() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.evalStarted++;
    }
  }

  static void evalSucceeded() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.evalSucceeded++;
    }
  }

  static void evalFailed(boolean budget) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.evalFailed++;
      if (budget) {
        c.evalFailedBudget++;
      } else {
        c.evalFailedOther++;
      }
    }
  }

  static void envConstructed(int depth) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.envConstructed++;
      c.envDepthHist[depth <= 1 ? 0 : indexBucket(depth)]++;
    }
  }

  /**
   * Record one variable lookup: {@code origin} 0 is {@code lookupVar}, 1 is {@link
   * CekMachine.CekEnvironment#lookup}. A negative {@code hops} marks an invalid index. {@code
   * jumpHops} counts the deep-loop transitions that took a genuine jump link ({@code cur.jump !=
   * cur.tail}); the remaining {@code hops - jumpHops} steps are linear tail steps.
   */
  static void lookupIndexed(int origin, int ix, int hops, int jumpHops) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.lookupCalls[origin]++;
      if (hops < 0) {
        c.lookupInvalid[origin]++;
        return;
      }
      c.lookupIndexHist[origin][indexBucket(ix)]++;
      c.lookupHops[origin] += hops;
      c.lookupJumpHops[origin] += jumpHops;
      if (hops > c.lookupMaxHops[origin]) {
        c.lookupMaxHops[origin] = hops;
      }
    }
  }

  static void builtinAppConstructed(int ordinal, int size) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.builtinAppArity[ordinal][Math.min(size, 6)]++;
    }
  }

  static void builtinArgsFromList(int size) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.builtinArgsFromList[Math.min(size, 7)]++;
    }
  }

  static void builtinArgsAppend(int fromSize, int arrays, int slots, int copied) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.builtinArgsAppendFrom[Math.min(fromSize, 7)]++;
      c.builtinArgsMoreArrays += arrays;
      c.builtinArgsMoreSlots += slots;
      c.builtinArgsMoreCopied += copied;
    }
  }

  static void conHit() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.conHits++;
    }
  }

  static void conMiss() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.conMisses++;
    }
  }

  static void conIntCacheHit() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.conIntCacheHits++;
    }
  }

  static void builtinAttempt(int ordinal, int route) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.builtinCalls[ordinal]++;
      c.builtinRoute[ordinal][route]++;
    }
  }

  static void stackDepth(int sp) {
    Collector c = CURRENT.get();
    if (c != null && sp > c.stackMaxDepth) {
      c.stackMaxDepth = sp;
    }
  }

  static void stackGrew(int copiedSlots) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.stackGrowEvents++;
      c.stackCopiedSlots += copiedSlots;
    }
  }

  static void fusionReject(int reason) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.fusionReject[reason]++;
    }
  }

  static void containerReq(int op) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerReq[op]++;
    }
  }

  static void containerPrimaryHit(int op) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerPrimaryHit[op]++;
    }
  }

  static void containerSecondaryHit(int op) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerSecondaryHit[op]++;
    }
  }

  static void containerMiss(int op) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerMiss[op]++;
    }
  }

  static void containerTypeReject(int op) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerTypeReject[op]++;
    }
  }

  static void containerChildBytes(int op, int bytes) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerChildBytes[op] += bytes;
    }
  }

  static void containerStored(boolean displaced) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.containerInsert++;
      if (displaced) {
        c.containerDisplace++;
      }
    }
  }

  static void leafReq(int kind) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.leafReq[kind]++;
    }
  }

  static void leafHit(int kind) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.leafHit[kind]++;
    }
  }

  static void leafMiss(int kind) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.leafMiss[kind]++;
    }
  }

  static void leafStore(int kind) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.leafStore[kind]++;
    }
  }

  static void leafSeeded() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.leafSeeded++;
    }
  }

  static void sizeReq() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.sizeReq++;
    }
  }

  static void sizeHit() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.sizeHit++;
    }
  }

  static void sizeMiss() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.sizeMiss++;
    }
  }

  static void sizeStore() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.sizeStore++;
    }
  }

  static void sizeSeeded() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.sizeSeeded++;
    }
  }

  static void deferRoute(int route, long resultBits) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.deferRoute[route]++;
      if (route == DEFER_CREATED) {
        int b =
            resultBits <= 8192
                ? 0
                : resultBits <= 16384
                    ? 1
                    : resultBits <= 32768
                        ? 2
                        : resultBits <= 65536
                            ? 3
                            : resultBits <= 131072
                                ? 4
                                : resultBits <= 262144 ? 5 : resultBits <= 1048576 ? 6 : 7;
        c.deferResultBits[b]++;
      }
    }
  }

  static void deferRegistryLookup(boolean hit) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.deferRegistryLookup++;
      if (hit) {
        c.deferRegistryHit++;
      }
    }
  }

  static void deferMaterialize(boolean cached) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.deferMaterializeReq++;
      if (cached) {
        c.deferMaterializeCached++;
      } else {
        c.deferMaterializeActual++;
      }
    }
  }

  static void deferCompare(boolean forced) {
    Collector c = CURRENT.get();
    if (c != null) {
      if (forced) {
        c.deferCompareForced++;
      } else {
        c.deferCompareShortcut++;
      }
    }
  }

  static void deferEquals(boolean forced) {
    Collector c = CURRENT.get();
    if (c != null) {
      if (forced) {
        c.deferEqualsForced++;
      } else {
        c.deferEqualsShortcut++;
      }
    }
  }

  static void consListConstructed() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.consListConstructed++;
    }
  }

  static void consListMaterialized(int elements) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.consListMaterialized++;
      c.consListMaterializedElements += elements;
    }
  }

  static void consListMaterializeCached() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.consListMaterializeCached++;
    }
  }

  static void droppedHeadListConstructed() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.droppedHeadListConstructed++;
    }
  }

  static void tailCacheHit() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.tailCacheHit++;
    }
  }

  static void tailCacheMiss() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.tailCacheMiss++;
    }
  }

  static void saturatedArgsConstructed() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.saturatedArgsConstructed++;
    }
  }

  static void decodeStarted(int bytes) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.decodeReq++;
      c.decodeInputBytes += bytes;
    }
  }

  static void decodeFinished(long elapsedNs) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.decodeOk++;
      c.decodeTotalNs += elapsedNs;
    }
  }

  static void decodeFailed() {
    Collector c = CURRENT.get();
    if (c != null) {
      c.decodeFail++;
    }
  }

  static void decodePhase(int phase, long elapsedNs) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.decodePhaseNs[phase] += elapsedNs;
      c.decodePhaseCount[phase]++;
    }
  }

  static void termTag(int tag) {
    Collector c = CURRENT.get();
    if (c != null && tag >= 0 && tag < 16) {
      c.termTags[tag]++;
    }
  }

  static void constTypeTags(int n) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.constTypeTagTotal += n;
    }
  }

  static void groundConst(int kind) {
    Collector c = CURRENT.get();
    if (c != null && kind >= 0 && kind < 10) {
      c.groundConsts[kind]++;
    }
  }

  static void chunkPath(int path, int bytes) {
    Collector c = CURRENT.get();
    if (c != null && path >= 0 && path < 3) {
      c.chunkPaths[path]++;
      c.chunkBytes += bytes;
    }
  }

  static void dataPayload(int bytes) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.dataPayloadBytes += bytes;
    }
  }

  static void utf8Payload(int bytes) {
    Collector c = CURRENT.get();
    if (c != null) {
      c.utf8Bytes += bytes;
    }
  }
}
