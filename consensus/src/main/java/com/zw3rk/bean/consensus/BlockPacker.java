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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Selects a forge body that respects the enacted block-size and block-execution-unit limits.
 *
 * <p>The packer is intentionally conservative: it preserves candidate order, skips only the
 * transaction that would exceed a limit, and continues considering later candidates. It returns the
 * selected source objects alongside the raw forge inputs so producer wiring can drain only the
 * transactions actually included in the block.
 */
public final class BlockPacker {
  private BlockPacker() {}

  public record Limits(long maxBlockBodySize, long maxBlockExUnitsMem, long maxBlockExUnitsSteps) {
    /**
     * CON3-2: {@code -1L} is the unbounded sentinel for each execution-unit dimension (the ledger
     * itself uses a negative {@code MAX_BLOCK_EX_UNITS_UNSET} for absent caps, and an explicit
     * {@code 0} rejects any nonzero block total). Only {@code -1L} is the sentinel — any other
     * negative {@code long} stays a 64-bit unsigned-word limit (A21), so a huge enacted cap is
     * still enforced point-wise unsigned.
     */
    public static final Limits UNBOUNDED = new Limits(0, -1L, -1L);

    /**
     * A size-only limit: the body cap applies, both execution-unit dimensions are unbounded
     * (CON3-2). This is the spelling for legacy size-only callers that used {@code (size, 0, 0)} to
     * mean "no ex-unit limit" — under the new contract an explicit {@code 0} is a zero budget.
     */
    public Limits(long maxBlockBodySize) {
      this(maxBlockBodySize, -1L, -1L);
    }

    public static Limits from(ProtocolParams pparams) {
      return pparams == null
          ? UNBOUNDED
          : new Limits(
              pparams.maxBlockBodySize(),
              pparams.maxBlockExUnitsMem(),
              pparams.maxBlockExUnitsSteps());
    }

    public static Limits emptyBlockOnly() {
      return new Limits(BlockForge.body(List.of()).size());
    }

    boolean hasBodyLimit() {
      return maxBlockBodySize > 0;
    }

    /**
     * A21 + CON3-2: each execution-unit limit is a 64-bit unsigned word (one at or above {@code
     * 2^63} is a negative {@code long}), except the {@code -1L} unbounded sentinel. An enacted
     * {@code 0} is therefore an active zero budget, not "no limit".
     */
    boolean hasExUnitLimit() {
      return maxBlockExUnitsMem != -1L || maxBlockExUnitsSteps != -1L;
    }
  }

  public record Packed<T>(
      List<T> selected,
      List<RawTx> rawTxs,
      long bodySize,
      long exUnitsMem,
      long exUnitsSteps,
      int droppedForSize,
      int droppedForExUnits) {
    public Packed {
      selected = List.copyOf(selected);
      rawTxs = List.copyOf(rawTxs);
    }
  }

  /**
   * Which block body encoding the forge will WRITE, and therefore which one the packer must size.
   * {@link ForgeLoop} compares the encoded body with {@code maxBlockBodySize} after the packer ran,
   * so a packer that budgets for a different encoding signs a body that is refused and loses the
   * leader slot.
   */
  public enum BodyFormat {
    /** The Conway / pre-respin Dijkstra four-segment segwit body ({@link BlockForge#body}). */
    SEGWIT,
    /**
     * The respin v2 W42 non-segregated body {@code [[* block_transaction], leios_cert/nil,
     * peras_cert/nil]} with {@code block_transaction = [body, wits, aux/nil, is_valid]} ({@link
     * NonSegregatedBlockBody#assembleW36}). {@code extraBodyBytes} is the two certificate elements.
     */
    NON_SEGREGATED_W42
  }

  public static Packed<RawTx> packRaw(List<RawTx> candidates, Limits limits) {
    return pack(candidates, Function.identity(), limits, 0);
  }

  public static Packed<RawTx> packRaw(List<RawTx> candidates, Limits limits, long extraBodyBytes) {
    return pack(candidates, Function.identity(), limits, extraBodyBytes);
  }

  public static <T> Packed<T> pack(
      List<T> candidates, Function<T, RawTx> rawTx, Limits limits, long extraBodyBytes) {
    return pack(candidates, rawTx, limits, extraBodyBytes, BodyFormat.SEGWIT);
  }

  public static <T> Packed<T> pack(
      List<T> candidates,
      Function<T, RawTx> rawTx,
      Limits limits,
      long extraBodyBytes,
      BodyFormat format) {
    Objects.requireNonNull(candidates, "candidates");
    Objects.requireNonNull(rawTx, "rawTx");
    Objects.requireNonNull(format, "format");
    final boolean w42 = format == BodyFormat.NON_SEGREGATED_W42;
    if (extraBodyBytes < 0) {
      throw new IllegalArgumentException("extraBodyBytes must be non-negative");
    }
    Limits effective = limits == null ? Limits.UNBOUNDED : limits;
    List<T> selected = new ArrayList<>();
    List<RawTx> selectedRaw = new ArrayList<>();
    // PERF-ALLOC-4-1: the exact encoded body size below, tracked incrementally in O(1) per
    // candidate (heads + spliced payload bytes, exactly what BlockForge.body writes) instead of
    // re-encoding the whole body for every candidate.
    int bodyN = 0;
    int bodyWithAux = 0;
    int bodyInvalid = 0;
    long bodyPayload = 0;
    long bodySize =
        w42
            ? Math.addExact(1L + BlockForge.cborHeadBytes(0), extraBodyBytes)
            : bodySize(selectedRaw, extraBodyBytes);
    long exUnitsMem = 0;
    long exUnitsSteps = 0;
    int droppedForSize = 0;
    int droppedForExUnits = 0;

    for (T candidate : candidates) {
      RawTx tx = rawTx.apply(candidate);
      if (tx == null) {
        continue;
      }
      // M-PACKQ: reject what cannot possibly fit WITHOUT decoding the witness set. Appending
      // a transaction grows the encoded body by at least its own bytes — the four segments splice
      // body/witnessSet/auxiliaryData verbatim and the array/map headers framing them only ever
      // widen — so a candidate whose own bytes already overflow the remaining room is out. Past
      // the point where the block fills that is EVERY remaining candidate, and decoding each
      // one's witness set (plus re-encoding the whole ~88 KiB body for each of them, before
      // PERF-ALLOC-4-1) is what made one pack O(N × maxBlockBodySize): measured at the deployed
      // limits, 44 MB allocated for a 250-transaction mempool and 4.35 GB for a 10 000-transaction
      // one — producing the identical block (BlockPackerBench, gc.alloc.rate.norm).
      // ProducerWiring.packForForgeRechecked can run it twice per tick. This runs BEFORE the
      // ex-units decode so a full block rejects the tail in O(1) with ~zero allocation; it runs
      // before the exact size below, which it can only agree with.
      //
      // The bound never over-estimates, so it can only reject what the exact size below would have
      // rejected too: the selected set and the body size are unchanged, including the load-bearing
      // "skip the oversized one, still take a later smaller one" rule. (A candidate over BOTH the
      // size and ex-units budgets now counts as dropped-for-size rather than dropped-for-ex-units —
      // no pinned test covers that double violation; every pinned counter is single-cause.)
      if (effective.hasBodyLimit()
          && Math.addExact(bodySize, minimumBodyIncrement(tx)) > effective.maxBlockBodySize()) {
        droppedForSize++;
        continue;
      }

      ExUnits exUnits = declaredExUnits(tx);
      long nextMem = exUnitsMem + exUnits.mem;
      long nextSteps = exUnitsSteps + exUnits.steps;
      // A21: units are summed as 64-bit unsigned words; a sum past 2^64 - 1 is past every limit.
      if (exUnits.beyondWord
          || Long.compareUnsigned(nextMem, exUnitsMem) < 0
          || Long.compareUnsigned(nextSteps, exUnitsSteps) < 0
          || exceedsExUnits(effective, nextMem, nextSteps)) {
        droppedForExUnits++;
        continue;
      }

      int nextN = bodyN + 1;
      long nextBodySize;
      long nextPayload;
      int nextWithAux = bodyWithAux;
      int nextInvalid = bodyInvalid;
      if (w42) {
        // Coupled to DijkstraNonSegregatedBody.FRAMING == DEFINITE; an ENCODE_SEQ framing would
        // only over-estimate by at most a byte, never refuse.
        // NON_SEGREGATED_W42: outer array(3) head + transactions array head + each whole
        // block_transaction (array(4) head, the three parts verbatim, a nil byte when there is no
        // aux, the is_valid bool) + the cert elements. Exactly assembleW36's encoding.
        nextPayload =
            bodyPayload
                + 2L
                + tx.body().length
                + tx.witnessSet().length
                + (tx.auxiliaryData() != null ? tx.auxiliaryData().length : 1);
        nextBodySize =
            Math.addExact(1L + BlockForge.cborHeadBytes(nextN) + nextPayload, extraBodyBytes);
      } else {
        // The exact encoded size with tx appended: both array headers widen to nextN, the
        // aux/invalid headers to their new counts, and the payload grows by tx's spliced bytes
        // plus its index heads — byte-identical to BlockForge.body(selectedRaw + tx).size().
        int head = BlockForge.cborHeadBytes(bodyN);
        nextWithAux = bodyWithAux + (tx.auxiliaryData() != null ? 1 : 0);
        nextInvalid = bodyInvalid + (tx.valid() ? 0 : 1);
        nextPayload =
            bodyPayload
                + tx.body().length
                + tx.witnessSet().length
                + (tx.auxiliaryData() != null ? head + tx.auxiliaryData().length : 0)
                + (tx.valid() ? 0 : head);
        nextBodySize =
            Math.addExact(
                2L * BlockForge.cborHeadBytes(nextN)
                    + BlockForge.cborHeadBytes(nextWithAux)
                    + BlockForge.cborHeadBytes(nextInvalid)
                    + nextPayload,
                extraBodyBytes);
      }
      if (effective.hasBodyLimit() && nextBodySize > effective.maxBlockBodySize()) {
        droppedForSize++;
        continue;
      }

      selectedRaw.add(tx);
      bodyN = nextN;
      bodyWithAux = nextWithAux;
      bodyInvalid = nextInvalid;
      bodyPayload = nextPayload;
      selected.add(candidate);
      bodySize = nextBodySize;
      exUnitsMem = nextMem;
      exUnitsSteps = nextSteps;
    }

    return new Packed<>(
        selected,
        selectedRaw,
        bodySize,
        exUnitsMem,
        exUnitsSteps,
        droppedForSize,
        droppedForExUnits);
  }

  private static long bodySize(List<RawTx> txs, long extraBodyBytes) {
    return Math.addExact(BlockForge.body(txs).size(), extraBodyBytes);
  }

  /**
   * A <b>lower bound</b> on how much {@link BlockForge#body}'s encoding grows when {@code tx} is
   * appended (M-PACKQ). The transaction's three raw parts are spliced verbatim into the bodies,
   * witness-set and auxiliary segments; everything else the append touches — the array/map headers
   * and, for an auxiliary or phase-2-invalid transaction, its index — only adds bytes. So the real
   * increment is never smaller than this, and rejecting on it is always a decision the exact
   * re-encode would have reached as well.
   */
  private static long minimumBodyIncrement(RawTx tx) {
    long auxiliary = tx.auxiliaryData() == null ? 0L : tx.auxiliaryData().length;
    return (long) tx.body().length + tx.witnessSet().length + auxiliary;
  }

  /**
   * Whether the block's units {@code mem} and {@code steps} pass a set limit, every value a 64-bit
   * unsigned word (A21): the ledger compares a block's units with {@code maxBlockExUnits}
   * point-wise as {@code Natural}s ({@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-169}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-153} at {@code a8202cd7f3};
   * {@code Bbody.hs:246-248}, {@code ExUnits.hs:146-147} at {@code
   * cardano-ledger-conway-1.22.1.0}).
   */
  private static boolean exceedsExUnits(Limits limits, long mem, long steps) {
    if (!limits.hasExUnitLimit()) {
      return false;
    }
    return (limits.maxBlockExUnitsMem() != -1L
            && Long.compareUnsigned(mem, limits.maxBlockExUnitsMem()) > 0)
        || (limits.maxBlockExUnitsSteps() != -1L
            && Long.compareUnsigned(steps, limits.maxBlockExUnitsSteps()) > 0);
  }

  /**
   * The units a transaction's redeemers declare, summed as 64-bit unsigned words. The top witness
   * set is read as before. At W42 the armed projection adds each sub-transaction's redeemers
   * ({@code getTotalExUnits}). A projection that cannot read the body drops the transaction ({@code
   * beyondWord}), so a bad hierarchy cannot wedge the forge.
   */
  private static ExUnits declaredExUnits(RawTx tx) {
    ExUnits top;
    try {
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(tx.witnessSet());
      long mem = 0;
      long steps = 0;
      boolean beyondWord = false;
      for (WitnessSet.Redeemer redeemer : witnessSet.redeemers()) {
        long nextMem = mem + redeemer.exUnitsMem();
        long nextSteps = steps + redeemer.exUnitsSteps();
        beyondWord |=
            Long.compareUnsigned(nextMem, mem) < 0 || Long.compareUnsigned(nextSteps, steps) < 0;
        mem = nextMem;
        steps = nextSteps;
      }
      top = new ExUnits(mem, steps, beyondWord);
    } catch (IllegalStateException dijkstraWitnessSet) {
      try {
        top = decodeDijkstraExUnits(tx.witnessSet());
      } catch (RuntimeException corruptShape) {
        // T147: the fallback reads untrusted witness bytes too — an IllegalStateException
        // (or any other decode fault) there means "drop the transaction" exactly like an
        // unreadable sub-transaction below, never a node-wide halt.
        return new ExUnits(0L, 0L, true);
      }
    }
    List<WitnessSet.Redeemer> subs;
    try {
      subs = TxLevelProjection.active().subTransactionRedeemers(tx.body());
    } catch (RuntimeException seam) {
      return new ExUnits(0L, 0L, true);
    }
    return addRedeemers(top, subs);
  }

  /** {@code top} plus {@code extra}, unsigned. An empty extra list leaves {@code top} unchanged. */
  private static ExUnits addRedeemers(ExUnits top, List<WitnessSet.Redeemer> extra) {
    if (extra == null || extra.isEmpty()) {
      return top;
    }
    long mem = top.mem;
    long steps = top.steps;
    boolean beyondWord = top.beyondWord;
    for (WitnessSet.Redeemer redeemer : extra) {
      long nextMem = mem + redeemer.exUnitsMem();
      long nextSteps = steps + redeemer.exUnitsSteps();
      beyondWord |=
          Long.compareUnsigned(nextMem, mem) < 0 || Long.compareUnsigned(nextSteps, steps) < 0;
      mem = nextMem;
      steps = nextSteps;
    }
    return new ExUnits(mem, steps, beyondWord);
  }

  private record RedeemerKey(int tag, int index) {}

  private static ExUnits decodeDijkstraExUnits(byte[] rawWitnessSet) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long mapLen = r.readMapHeader();
    Map<RedeemerKey, long[]> byKey = new LinkedHashMap<>();
    for (long i = 0; mapLen < 0 ? !r.tryReadBreak() : i < mapLen; i++) {
      long key = r.readUInt();
      if (key != 5) {
        r.skipValue();
        continue;
      }
      int mt = r.peekMajorType();
      if (mt == 4) {
        long n = r.readArrayHeader();
        for (long j = 0; n < 0 ? !r.tryReadBreak() : j < n; j++) {
          long len = r.readArrayHeader();
          if (len != 4) {
            throw new IllegalStateException("redeemer entry must have 4 elements, got " + len);
          }
          long tagRaw = r.readUInt();
          long indexRaw = r.readUInt();
          if (Long.compareUnsigned(tagRaw, 6L) > 0
              || Long.compareUnsigned(indexRaw, 0xFFFFFFFFL) > 0) {
            throw new IllegalStateException("redeemer pointer out of domain");
          }
          int tag = (int) tagRaw;
          int index = (int) indexRaw;
          r.skipValue();
          long exLen = r.readArrayHeader();
          if (exLen != 2) {
            throw new IllegalStateException("ex_units must have 2 elements, got " + exLen);
          }
          long mem = r.readUInt();
          long steps = r.readUInt();
          byKey.put(new RedeemerKey(tag, index), new long[] {mem, steps});
        }
      } else if (mt == 5) {
        long n = r.readMapHeader();
        for (long j = 0; n < 0 ? !r.tryReadBreak() : j < n; j++) {
          long kLen = r.readArrayHeader();
          if (kLen != 2) {
            throw new IllegalStateException("redeemers map key must have 2 elements, got " + kLen);
          }
          long tagRaw = r.readUInt();
          long indexRaw = r.readUInt();
          if (Long.compareUnsigned(tagRaw, 6L) > 0
              || Long.compareUnsigned(indexRaw, 0xFFFFFFFFL) > 0) {
            throw new IllegalStateException("redeemer pointer out of domain");
          }
          int tag = (int) tagRaw;
          int index = (int) indexRaw;
          long vLen = r.readArrayHeader();
          if (vLen != 2) {
            throw new IllegalStateException(
                "redeemers map value must have 2 elements, got " + vLen);
          }
          r.skipValue();
          long exLen = r.readArrayHeader();
          if (exLen != 2) {
            throw new IllegalStateException("ex_units must have 2 elements, got " + exLen);
          }
          long mem = r.readUInt();
          long steps = r.readUInt();
          byKey.put(new RedeemerKey(tag, index), new long[] {mem, steps});
        }
      } else {
        throw new IllegalStateException("redeemers (key 5) must be array or map, got " + mt);
      }
    }
    long mem = 0;
    long steps = 0;
    boolean beyondWord = false;
    for (long[] units : byKey.values()) {
      long nextMem = mem + units[0];
      long nextSteps = steps + units[1];
      beyondWord |=
          Long.compareUnsigned(nextMem, mem) < 0 || Long.compareUnsigned(nextSteps, steps) < 0;
      mem = nextMem;
      steps = nextSteps;
    }
    return new ExUnits(mem, steps, beyondWord);
  }

  /** Summed units; {@code beyondWord} when a sum passed {@code 2^64 - 1} and wrapped. */
  private record ExUnits(long mem, long steps, boolean beyondWord) {}
}
