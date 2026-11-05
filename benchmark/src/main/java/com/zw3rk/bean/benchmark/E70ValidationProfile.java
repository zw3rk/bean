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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationCostProbe;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** Fully evaluates the captured e70 transaction independently against its reconstructed base. */
public final class E70ValidationProfile {
  private E70ValidationProfile() {}

  public static void main(String[] args) throws Exception {
    Path fixture =
        Path.of("../node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz");
    if (!Files.exists(fixture))
      fixture =
          Path.of("node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz");
    int warmup = 10, samples = 15;
    for (String arg : args) {
      if (arg.startsWith("--fixture=")) fixture = Path.of(arg.substring(10));
      else if (arg.startsWith("--warmup=")) warmup = Integer.parseInt(arg.substring(9));
      else if (arg.startsWith("--samples=")) samples = Integer.parseInt(arg.substring(10));
      else throw new IllegalArgumentException("unknown argument: " + arg);
    }
    byte[] bytes;
    try (var input = new GZIPInputStream(Files.newInputStream(fixture))) {
      bytes = input.readAllBytes();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    if (r.readArrayHeader() != 4) throw new IllegalStateException("fixture envelope");
    byte[] entry = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long n = r.readMapHeader();
    Map<Transaction.Input, byte[]> outputs = new HashMap<>();
    for (long i = 0; i < n; i++) {
      if (r.readArrayHeader() != 2) throw new IllegalStateException("fixture input");
      Transaction.Input key =
          new Transaction.Input(r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
      outputs.put(key, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    }
    long[] v3 = costs(r), v4 = costs(r);
    CostModels models = new CostModels(Map.of(CostModels.PLUTUS_V3, v3, CostModels.PLUTUS_V4, v4));
    ProtocolParams params =
        new ProtocolParams(
            44,
            155381,
            2_000_000,
            500_000_000,
            16384,
            4310,
            Ratio.ofLong(15),
            150,
            5000,
            3,
            16_500_000,
            10_000_000_000L,
            100_000_000_000L,
            models,
            Ratio.of(577, 10000),
            Ratio.of(721, 10_000_000));
    SettledStore store =
        new SettledStore() {
          public UtxoLookup lookup(byte[] id, long index) {
            byte[] raw = outputs.get(new Transaction.Input(id, index));
            return raw == null ? UtxoLookup.ABSENT : new UtxoLookup.Present(raw);
          }

          public void put(byte[] id, long index, byte[] value, long slot) {
            throw new UnsupportedOperationException();
          }

          public void delete(byte[] id, long index, long slot) {
            throw new UnsupportedOperationException();
          }

          public UtxoRun flush(long slot) {
            throw new UnsupportedOperationException();
          }

          public long highestFlushedSlot() {
            return 0;
          }
        };
    LeiosPrototype.arm(LeiosPrototype.W42);
    DijkstraTx.DecodedTransaction tx = DijkstraTx.decodeClosureEntry(entry);
    if (tx.body().conway().referenceInputs().size() != 180)
      throw new IllegalStateException("expected 180 references");
    LedgerHandle base = LedgerHandle.base(store);
    var cpu = ManagementFactory.getThreadMXBean();
    if (cpu.isCurrentThreadCpuTimeSupported() && !cpu.isThreadCpuTimeEnabled())
      cpu.setThreadCpuTimeEnabled(true);
    System.out.println(
        "iteration,kind,wall_ns,calling_thread_cpu_ns,lookup_count,decode_count,lookup_ns,decode_ns,asset_copy_ns,phase1_ns,phase2_ns,apply_ns");
    for (int i = 0; i < warmup + samples; i++) {
      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(1_515_333L, params, 0, CertState.EMPTY, GovState.EMPTY, true);
      applier.setSlotTime(SlotTime.of(1_792_281_600_000L, 0L));
      try (ValidationCostProbe.Session probe = ValidationCostProbe.begin()) {
        long c = cpu.getCurrentThreadCpuTime(), t = System.nanoTime();
        LedgerHandle result = applier.applyDecoded(base, tx);
        long elapsed = System.nanoTime() - t, used = cpu.getCurrentThreadCpuTime() - c;
        if (result.depth() != 1) throw new IllegalStateException("unexpected result depth");
        Map<ValidationCostProbe.Work, Long> counts = probe.counts(), nanos = probe.nanos();
        System.out.printf(
            "%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
            i,
            i < warmup ? "warmup" : "sample",
            elapsed,
            used,
            counts.getOrDefault(ValidationCostProbe.Work.RAW_LOOKUP, 0L),
            counts.getOrDefault(ValidationCostProbe.Work.OUTPUT_DECODE, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.RAW_LOOKUP, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.OUTPUT_DECODE, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.ASSET_COPY, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.PHASE1, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.PHASE2, 0L),
            nanos.getOrDefault(ValidationCostProbe.Work.STATE_APPLY, 0L));
      }
    }
  }

  private static long[] costs(CborReader r) {
    long[] values = new long[(int) r.readArrayHeader()];
    for (int i = 0; i < values.length; i++) values[i] = r.readInt();
    return values;
  }
}
