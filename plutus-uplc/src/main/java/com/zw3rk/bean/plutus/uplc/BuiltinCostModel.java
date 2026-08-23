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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The per-builtin CPU + memory cost functions, loaded from the vendored
 * {@code builtinCostModelE.json} (see {@code resources/cost-model/README.md}).
 *
 * <p>Each builtin maps to a {@code cpu} and a {@code memory} {@link CostingFun}.
 * To cost a saturated builtin application we compute the size of each argument
 * (via {@link ExMemory}, with a few per-builtin overrides where Plutus feeds an
 * argument through a special size measure) and evaluate both functions.
 */
public final class BuiltinCostModel {

  private static final System.Logger LOG = System.getLogger(BuiltinCostModel.class.getName());

    private record Entry(CostingFun cpu, CostingFun mem) {}

    private final Map<UplcAst.BuiltinFunction, Entry> entries;

    private BuiltinCostModel(Map<UplcAst.BuiltinFunction, Entry> entries) {
        this.entries = entries;
    }

    /** The default model parsed from the vendored variant-E parameters. */
    static final BuiltinCostModel DEFAULT = load("/cost-model/builtinCostModelE.json");

    /** Parse a builtin cost model from a classpath JSON resource. */
    static BuiltinCostModel load(String resource) {
        return fromObject(MiniJson.parseObject(readResource(resource)));
    }

    /**
     * Build a builtin cost model from an already-parsed object — the same shape
     * {@link #load} parses from JSON. Shared so a model reconstructed from an
     * on-chain flat vector ({@link CostModelFromFlat}) is built through the
     * identical {@link CostingFun#fromJson} path as the vendored variant-E JSON.
     */
    static BuiltinCostModel fromObject(Map<String, Object> obj) {
        // Index our enum's builtins by their canonical textual (JSON) name.
        Map<String, UplcAst.BuiltinFunction> byName = new java.util.HashMap<>();
        for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
            byName.put(UplcParser.builtinName(b), b);
        }
        var map = new EnumMap<UplcAst.BuiltinFunction, Entry>(UplcAst.BuiltinFunction.class);
        for (var e : obj.entrySet()) {
            UplcAst.BuiltinFunction fn = byName.get(e.getKey());
            if (fn == null) {
                continue; // a builtin we don't model (none expected for variant E)
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> spec = (Map<String, Object>) e.getValue();
            CostingFun cpu = CostingFun.fromJson(spec.get("cpu"));
            CostingFun mem = CostingFun.fromJson(spec.get("memory"));
            map.put(fn, new Entry(cpu, mem));
        }
        return new BuiltinCostModel(map);
    }

    /**
     * The execution budget of one saturated builtin application, given its
     * (already-forced) constant arguments.
     */
    ExBudget cost(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
        Entry e = entries.get(fn);
        if (e == null) {
            // No cost entry (e.g. an aggregate BLS op outside variant E). Charge
            // nothing rather than guess — these never appear in the corpus.
            return ExBudget.ZERO;
        }
        long[] sizes = argSizes(fn, args);
        return costFromSizes(fn, sizes);
    }

    /**
     * The execution budget of a builtin from <em>already-computed</em> argument
     * sizes, bypassing the argument-to-size measure. Used by the A3 cross-check to
     * compare two models' cost functions point-wise on a sweep of sizes (so equal
     * output proves identical shape + coefficients). Returns {@link ExBudget#ZERO}
     * for a builtin the model has no entry for.
     */
    ExBudget costFromSizes(UplcAst.BuiltinFunction fn, long[] sizes) {
        Entry e = entries.get(fn);
        if (e == null) {
            return ExBudget.ZERO;
        }
        return new ExBudget(e.cpu().cost(sizes), e.mem().cost(sizes));
    }

    /**
     * The sizes fed to the cost functions: the default {@link ExMemory#memUsage}
     * for each argument, with the per-builtin overrides where Plutus uses a
     * special size measure (the width as words for {@code integerToByteString},
     * a Value's max-depth for {@code lookupCoin}/{@code insertCoin}, the Data
     * node count for {@code unValueData}, …).
     */
    private static long[] argSizes(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
        long[] sizes = new long[args.size()];
        for (int i = 0; i < args.size(); i++) {
            sizes[i] = ExMemory.memUsage(args.get(i));
        }
        // RCA-only diagnostic (work/classA-rca): dump byte lengths + computed word-sizes for the
        // bytestring-comparison builtins so a cost divergence can be reconciled to the exact call.
        if (Boolean.getBoolean("cardano.bean.rca.bsdump")
            && (fn == UplcAst.BuiltinFunction.EQUALS_BYTESTRING
                || fn == UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING)) {
            StringBuilder dbg = new StringBuilder("[bsdump] " + fn + " lens=");
            for (UplcAst.Const a : args) {
                if (a instanceof UplcAst.Const.ByteStringValue(var bs)) {
                    dbg.append(bs.length).append(' ');
                }
            }
            dbg.append("sizes=").append(java.util.Arrays.toString(sizes));
            LOG.log(System.Logger.Level.WARNING, dbg);
        }
        switch (fn) {
            case INTEGER_TO_BYTE_STRING -> {
                // arg1 (the width) is NumBytesCostedAsNumWords.
                if (sizes.length > 1 && args.get(1) instanceof UplcAst.Const.IntegerValue(var w)) {
                    sizes[1] = ExMemory.numBytesAsWords(w);
                }
            }
            case REPLICATE_BYTE -> {
                // arg0 (the count) is NumBytesCostedAsNumWords.
                if (args.get(0) instanceof UplcAst.Const.IntegerValue(var n)) {
                    sizes[0] = ExMemory.numBytesAsWords(n);
                }
            }
            case LOOKUP_COIN -> {
                // arg2 (the Value) is ValueMaxDepth.
                if (sizes.length > 2 && args.get(2) instanceof UplcAst.Const.ValueValue(var v)) {
                    sizes[2] = ExMemory.valueMaxDepth(v);
                }
            }
            case INSERT_COIN -> {
                // arg3 (the Value) is ValueMaxDepth.
                if (sizes.length > 3 && args.get(3) instanceof UplcAst.Const.ValueValue(var v)) {
                    sizes[3] = ExMemory.valueMaxDepth(v);
                }
            }
            case UN_VALUE_DATA -> {
                // arg0 (the Data) is costed by its node count.
                if (args.get(0) instanceof UplcAst.Const.DataValue(var cbor)) {
                    sizes[0] = ExMemory.dataNodeCount(cbor);
                }
            }
            case DROP_LIST -> {
                // arg0 (the drop count) is IntegerCostedLiterally (|n|).
                if (args.get(0) instanceof UplcAst.Const.IntegerValue(var n)) {
                    sizes[0] = ExMemory.integerLiterally(n);
                }
            }
            default -> { /* default measures already computed */ }
        }
        return sizes;
    }

    private static String readResource(String resource) {
        try (InputStream in = BuiltinCostModel.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("cost-model resource not found: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to read cost-model resource " + resource, ex);
        }
    }
}
