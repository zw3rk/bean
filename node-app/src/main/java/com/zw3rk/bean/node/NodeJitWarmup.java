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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CompiledCek;
import com.zw3rk.bean.plutus.uplc.CompiledProgram;
import com.zw3rk.bean.plutus.uplc.CompiledRegion;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.DeepStack;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * P3-C: non-blocking background startup JIT warmup for the cold block #1.
 *
 * <p>Block #0 costs ~5× a warm block (134.2 ms vs 24.9 ms on {@code fast-plutus}), almost all of
 * it the JVM compiling the hot paths (crypto, CBOR/tx decode, the UPLC tiers, mempool admission)
 * for the first time. This daemon runs those paths on tiny synthetic inputs while the node is
 * still booting, so the C1/C2 compilers have already seen them before slot 0 arrives.
 *
 * <p>Fire-and-forget: a single low-priority daemon thread, no disk I/O, no network I/O, no
 * mutation of global node state (every object it touches is method-local). Any failure is logged
 * at {@code DEBUG} and the boot continues. Wire-up must stay <em>after</em> {@link
 * Ed25519#setBackend} (see {@code BootConfigStage}): the warmup verifies a signature, which
 * latches the verifier.
 */
public final class NodeJitWarmup {

  private static final System.Logger LOG = System.getLogger(NodeJitWarmup.class.getName());

  /** {@code -Dcardano.bean.jitWarmup=false} skips the warmup (default on). */
  public static final String ENABLED_PROPERTY = "cardano.bean.jitWarmup";

  /** Latches the single launch per JVM; the same future is returned to every caller. */
  private static final AtomicBoolean STARTED = new AtomicBoolean(false);

  private static volatile CompletableFuture<Void> future;

  /** Iterations per stage; four stages, ~200 hot-path passes total, well under 150 ms. */
  private static final int ITERATIONS = 50;

  private NodeJitWarmup() {}

  /**
   * Launch the warmup once per JVM on a low-priority daemon thread. Idempotent: concurrent and
   * repeated calls return the same future. When disabled via {@link #ENABLED_PROPERTY} returns an
   * already-completed future without running anything.
   */
  public static synchronized CompletableFuture<Void> startAsync() {
    if (!Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"))) {
      return CompletableFuture.completedFuture(null);
    }
    if (STARTED.compareAndSet(false, true)) {
      CompletableFuture<Void> pending = new CompletableFuture<>();
      future = pending;
      Thread warmup = new Thread(() -> runQuietly(pending), "bean-jit-warmup");
      warmup.setDaemon(true);
      warmup.setPriority(Thread.MIN_PRIORITY);
      warmup.start();
    }
    return future;
  }

  private static void runQuietly(CompletableFuture<Void> pending) {
    try {
      runWarmup();
    } catch (Throwable t) {
      // Never crash node boot: the node simply runs its first block cold, as before.
      LOG.log(System.Logger.Level.DEBUG, "bean-jit-warmup failed (non-fatal, boot continues)", t);
    } finally {
      pending.complete(null);
    }
  }

  /**
   * Run every hot stage on tiny synthetic inputs. Package-private for direct unit testing; the
   * daemon wraps it in a {@code Throwable} guard, so it must complete without throwing.
   */
  static void runWarmup() {
    // ── 1. Crypto: hashing + sign/verify (libsodium backend already installed by the caller). ──
    byte[] seed = new byte[32];
    for (int i = 0; i < seed.length; i++) {
      seed[i] = (byte) (0x42 + i);
    }
    byte[] message = "bean-jit-warmup".getBytes(StandardCharsets.UTF_8);
    byte[] publicKey = Ed25519.derivePublicKey(seed);
    byte[] signature = Ed25519.sign(seed, message);

    // ── 2. CBOR + tx decode: one tiny synthetic valid 4-element Conway tx, decoded per pass. ──
    byte[] tx = syntheticTx();

    // ── 3. Plutus UPLC: compile once, evaluate per pass (alternating programs so addInteger,
    // ifThenElse and sha2_256 are all executed, warming the builtin semantics with them). ──
    CekMachine.MachineParameters params =
        new CekMachine.MachineParameters(
            PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0);
    CompiledProgram arithmetic =
        DeepStack.run("bean-jit-warmup", () -> CompiledProgram.compile(arithmeticValidator()));
    CompiledProgram hashing =
        DeepStack.run("bean-jit-warmup", () -> CompiledProgram.compile(hashingValidator()));
    List<UplcAst.Const> args = List.of(new UplcAst.Const.UnitValue());

    for (int i = 0; i < ITERATIONS; i++) {
      Blake2b.hash256(message);
      Blake2b.hash224(message);
      if (!Ed25519.verify(publicKey, message, signature)) {
        throw new IllegalStateException("bean-jit-warmup self-check failed: bad signature");
      }

      CborReader reader = new CborReader(MemorySegment.ofArray(tx));
      if (reader.readArrayHeader() != 4) {
        throw new IllegalStateException("bean-jit-warmup self-check failed: bad tx envelope");
      }
      reader.readRawItem(); // body
      reader.readRawItem(); // witness set
      if (!reader.readBool()) {
        throw new IllegalStateException("bean-jit-warmup self-check failed: bad is_valid flag");
      }
      reader.readNull(); // auxiliary data
      ConwayTx.decodeTransaction(tx);

      CompiledProgram program = (i & 1) == 0 ? arithmetic : hashing;
      DeepStack.run(
          "bean-jit-warmup", () -> CompiledCek.runApplied(program, args, new CostModel(), params));
    }

    // ── 4. Ledger + mempool: admit the synthetic tx into a throwaway pool, touch ledger state. ──
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.admit(tx, true);
    LedgerState ledgerState = new LedgerState();
    if (ledgerState == null) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: no ledger state");
    }
    // Pin the region tier's classes even when the tier is disabled (noteHot early-outs then).
    CompiledRegion.regionsInstalled();
  }

  /** {@code (\_ -> ifThenElse True (addInteger 1 2) …)} over delayed integer constants. */
  private static UplcAst.Term arithmeticValidator() {
    UplcAst.Term add =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()),
                constant(1)),
            constant(2));
    UplcAst.Term gate =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Force(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index())),
            new UplcAst.Term.Constant(UplcAst.Const.BoolValue.TRUE));
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(gate, new UplcAst.Term.Delay(add)),
            new UplcAst.Term.Delay(constant(0)));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), new UplcAst.Term.Force(applied));
  }

  /** {@code (\_ -> sha2_256 #010203)} over a short byte string. */
  private static UplcAst.Term hashingValidator() {
    UplcAst.Term sha =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SHA2_256.index()),
            new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3})));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), sha);
  }

  private static UplcAst.Term constant(long value) {
    return new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(value)));
  }

  /**
   * A tiny synthetic valid 4-element Conway tx {@code [body, witnesses, is_valid, aux]}: one input,
   * one enterprise output, a fee, an empty witness set, {@code true}, no auxiliary data. Same shape
   * as the mempool regression fixtures, so it decodes and admits in relaxed mode.
   */
  private static byte[] syntheticTx() {
    byte[] txId = new byte[32];
    txId[0] = 0x42;
    byte[] address = new byte[29];
    for (int i = 0; i < address.length; i++) {
      address[i] = 0x10;
    }
    address[0] = 0x60;
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
