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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.mux.NodeFatal;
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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Best-effort JIT warmup executed once on a daemon thread shortly after boot. Exercises the hot
 * paths the first live block would otherwise pay for cold: Ed25519/libsodium signatures,
 * Blake2b hashing, CBOR encode/decode plus {@link ConwayTx} decode and the {@link
 * TxLevelProjection.TxLevel} era projection, realistic Plutus V1/V2/V3 evaluation through {@link
 * CompiledProgram} (integer, boolean, hashing, Data/list, serialise and ed25519-signature
 * builtins under both the legacy and Dijkstra machine rules, plus the {@link
 * ScriptContextBuilder} / {@link Phase2Validator} script-context helpers for all three Plutus
 * languages), and the ledger/mempool admission path (first blocks otherwise pay L2a/L2b + C2
 * compile latency on these).
 *
 * <p>Strictly bounded: async background work only, zero impact on startup readiness, and the
 * evaluation rounds stop at a hard 200&nbsp;ms deadline so total work stays under 250&nbsp;ms on
 * any machine. No disk I/O, no network I/O; class loading only (the preload targets are resolved
 * reflectively so a missing optional component can never break startup).
 *
 * <p>Fire-and-forget: a single low-priority daemon thread, no disk I/O, no network I/O, no
 * mutation of global node state (every object it touches is method-local). Any failure is logged
 * at {@code DEBUG} and the boot continues. Wire-up must stay <em>after</em> {@link
 * Ed25519#setBackend} (see {@code BootConfigStage}): the warmup verifies a signature, which
 * latches the verifier.
 */
final class NodeJitWarmup {

  private static final System.Logger LOG = System.getLogger(NodeJitWarmup.class.getName());

  /** {@code -Dcardano.bean.jitWarmup=false} skips the warmup (default on). */
  public static final String ENABLED_PROPERTY = "cardano.bean.jitWarmup";

  /** Latches the single launch per JVM; the same future is returned to every caller. */
  private static final AtomicBoolean STARTED = new AtomicBoolean(false);

  private static volatile CompletableFuture<Void> future;

  /** Hard cap for the Plutus evaluation rounds; the whole warmup stays under 250 ms. */
  private static final long PLUTUS_WARMUP_BUDGET_NANOS = 200_000_000L;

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
      warmup.setUncaughtExceptionHandler(NodeFatal.HANDLER);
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
    if (!Ed25519.verify(publicKey, message, signature)) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: bad signature");
    }
    Blake2b.hash256(message);
    Blake2b.hash224(message);

    // ── 2. CBOR + tx decode + era projection: one tiny synthetic valid 4-element Conway tx. ──
    byte[] tx = syntheticTx();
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
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(tx);
    TxLevelProjection.TxLevel level = TxLevelProjection.TxLevel.of(decoded.body());
    if (level.inputs().size() != 1) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: bad projection");
    }

    // ── 3. Plutus UPLC: compile once, evaluate per round until the hard deadline. ──
    int plutusRounds = warmPlutus(message, publicKey, signature);
    if (plutusRounds < 1) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: no plutus rounds");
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
    try {
      Class.forName("com.zw3rk.bean.ledger.conway.LedgerValidator");
      Class.forName("com.zw3rk.bean.ledger.conway.Mempool");
      Class.forName("com.zw3rk.bean.plutus.uplc.CekMachine");
      Class.forName("com.zw3rk.bean.plutus.uplc.CompiledProgram");
      LedgerState.class.getName();
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: preload", e);
    }
  }

  /**
   * Evaluate small realistic programs through {@link CompiledProgram} under every supported
   * machine-rules × major × program-version combination, plus the script-context helpers for
   * Plutus V1/V2/V3. Each program carries a self-checking expectation so a silent no-op fails
   * loudly instead of warming nothing; combinations the platform rejects are dropped after a
   * single pre-flight probe. Rounds repeat until the hard deadline, so slow machines do less work
   * and fast machines compile deeper — total time is bounded either way. Returns the rounds
   * completed.
   */
  private static int warmPlutus(byte[] message, byte[] publicKey, byte[] signature) {
    record Program(CompiledProgram program, java.util.function.Predicate<CekMachine.CekValue> check) {}
    List<Program> programs =
        List.of(
            new Program(
                CompiledProgram.compile(arithmeticValidator()),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c.equals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)))),
            new Program(
                CompiledProgram.compile(hashingValidator()),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c instanceof UplcAst.Const.ByteStringValue bytes
                        && bytes.bytes().length == 32),
            new Program(
                CompiledProgram.compile(equalityValidator()),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c.equals(UplcAst.Const.BoolValue.TRUE)),
            new Program(
                CompiledProgram.compile(dataRoundTripValidator()),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c.equals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(7)))),
            new Program(
                CompiledProgram.compile(serialisedValidator()),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c instanceof UplcAst.Const.ByteStringValue bytes
                        && bytes.bytes().length > 0),
            new Program(
                CompiledProgram.compile(edVerifyValidator(publicKey, message, signature)),
                result ->
                    result instanceof CekMachine.CekValue.Con(var c)
                        && c.equals(UplcAst.Const.BoolValue.TRUE)));
    CekMachine.MachineParameters[] parameters = {
      new CekMachine.MachineParameters(
          PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0),
      new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_2_0),
      new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 11, UplcAst.Version.V1_1_0),
      new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 10, UplcAst.Version.V1_1_0),
    };
    List<UplcAst.Const> args = List.of(new UplcAst.Const.UnitValue());
    // Pre-flight: keep only the rules combinations the platform evaluates cleanly, so a
    // version-gated combination can never fail the warmup (or burn every round throwing). A
    // self-check mismatch still fails loudly: it means a program warms nothing.
    List<CekMachine.MachineParameters> live = new java.util.ArrayList<>();
    for (CekMachine.MachineParameters params : parameters) {
      List<CekMachine.CekValue> results = new java.util.ArrayList<>();
      try {
        for (Program entry : programs) {
          results.add(
              DeepStack.run(
                  "bean-jit-warmup",
                  () -> CompiledCek.runApplied(entry.program, args, new CostModel(), params)));
        }
      } catch (RuntimeException e) {
        // Version-gated combination: skip it; the surviving combinations still warm the
        // shared CEK, builtin and context paths.
        LOG.log(
            System.Logger.Level.DEBUG,
            "bean-jit-warmup dropping version-gated combination " + params,
            e);
        continue;
      }
      for (int i = 0; i < programs.size(); i++) {
        if (!programs.get(i).check.test(results.get(i))) {
          throw new IllegalStateException("bean-jit-warmup self-check failed: plutus program");
        }
      }
      live.add(params);
    }
    if (live.isEmpty()) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: no plutus rules combo");
    }
    ContextFixture context = ContextFixture.build();
    // Exercise the script-context prefix build and the language collector for every Plutus
    // language, exactly as block adoption builds them (no scripts needed: the TxInfo prefix is
    // the per-transaction cost this warms).
    for (WitnessSet.PlutusScript.Language language :
        new WitnessSet.PlutusScript.Language[] {
          WitnessSet.PlutusScript.Language.V1,
          WitnessSet.PlutusScript.Language.V2,
          WitnessSet.PlutusScript.Language.V3,
        }) {
      UplcAst.Term[] arguments =
          ScriptContextBuilder.arguments(
              language,
              context.redeemer,
              context.tx,
              context.witnesses,
              context.utxo,
              context.slotTime,
              11);
      if (arguments == null || arguments.length == 0) {
        throw new IllegalStateException("bean-jit-warmup self-check failed: no script context");
      }
    }
    if (Phase2Validator.plutusLanguagesUsed(context.tx, context.witnesses, context.utxo, null)
        == null) {
      throw new IllegalStateException("bean-jit-warmup self-check failed: no language set");
    }
    long deadline = System.nanoTime() + PLUTUS_WARMUP_BUDGET_NANOS;
    int rounds = 0;
    while (true) {
      for (CekMachine.MachineParameters params : live) {
        for (int i = 0; i < programs.size(); i++) {
          Program entry = programs.get(i);
          CekMachine.CekValue result =
              DeepStack.run(
                  "bean-jit-warmup",
                  () -> CompiledCek.runApplied(entry.program, args, new CostModel(), params));
          if (rounds == 0 && !entry.check.test(result)) {
            throw new IllegalStateException("bean-jit-warmup self-check failed: plutus program");
          }
        }
      }
      for (WitnessSet.PlutusScript.Language language :
          new WitnessSet.PlutusScript.Language[] {
            WitnessSet.PlutusScript.Language.V1,
            WitnessSet.PlutusScript.Language.V2,
            WitnessSet.PlutusScript.Language.V3,
          }) {
        ScriptContextBuilder.arguments(
            language, context.redeemer, context.tx, context.witnesses, context.utxo,
            context.slotTime, 11);
      }
      rounds++;
      if (System.nanoTime() >= deadline) {
        break;
      }
    }
    return rounds;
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

  /** {@code (\_ -> equalsInteger (addInteger 40 2) 42)} — exercises the boolean path. */
  private static UplcAst.Term equalityValidator() {
    UplcAst.Term sum =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()),
                constant(40)),
            constant(2));
    UplcAst.Term equals =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.EQUALS_INTEGER.index()), sum),
            constant(42));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), equals);
  }

  /**
   * {@code (\_ -> fstPair (unConstrData (constrData 7 (mkNilData unit))))} — exercises the
   * Data/list builtin path.
   */
  private static UplcAst.Term dataRoundTripValidator() {
    UplcAst.Term nil =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.MK_NIL_DATA.index()),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    UplcAst.Term constr =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CONSTR_DATA.index()),
                constant(7)),
            nil);
    UplcAst.Term unConstr =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.UN_CONSTR_DATA.index()), constr);
    // FST_PAIR takes two forces before its argument (like IF_THEN_ELSE takes one above).
    UplcAst.Term fst =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Force(
                new UplcAst.Term.Force(
                    new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.FST_PAIR.index()))),
            unConstr);
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), fst);
  }

  /** {@code (\_ -> serialiseData (constrData 1 (mkNilData unit)))} — a non-empty serialisation. */
  private static UplcAst.Term serialisedValidator() {
    UplcAst.Term nil =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.MK_NIL_DATA.index()),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    UplcAst.Term constr =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CONSTR_DATA.index()),
                constant(1)),
            nil);
    UplcAst.Term serialised =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SERIALISE_DATA.index()), constr);
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), serialised);
  }

  /** {@code (\_ -> verifyEd25519Signature vkey msg sig)} over this boot's real signature. */
  private static UplcAst.Term edVerifyValidator(byte[] publicKey, byte[] message, byte[] signature) {
    UplcAst.Term verify =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(
                        UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE.index()),
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.ByteStringValue(publicKey.clone()))),
                new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(message.clone()))),
            new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(signature.clone())));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), verify);
  }

  private static UplcAst.Term constant(long value) {
    return new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(value)));
  }

  /** A minimal synthetic transaction that exercises the script-context prefix builders. */
  private record ContextFixture(
      Transaction tx,
      WitnessSet witnesses,
      WitnessSet.Redeemer redeemer,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    static ContextFixture build() {
      byte[] inputId = new byte[32];
      inputId[0] = 0x51;
      Transaction.Input input = new Transaction.Input(inputId, 0);
      Transaction tx = new Transaction(new byte[32], List.of(input), List.of(), 170_000L);
      byte[] unitData = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
      WitnessSet.Redeemer redeemer =
          new WitnessSet.Redeemer(
              WitnessSet.Redeemer.Tag.SPEND, 0, null, unitData, 1_000_000L, 400_000L);
      WitnessSet witnesses =
          new WitnessSet(
              List.of(),
              List.of(),
              List.of(),
              List.of(),
              List.of(),
              List.of(),
              List.of(redeemer));
      UtxoEntry entry =
          new UtxoEntry(
              5_000_000L,
              Credential.scriptHash(new byte[28]),
              null,
              MultiAsset.EMPTY,
              null,
              null,
              new Transaction.Output.OutputDatum(
              Blake2b.hash256(new byte[] {(byte) 0x80}), null),
              0);
      return new ContextFixture(
          tx, witnesses, redeemer, Map.of(input, entry), SlotTime.of(1_666_656_000_000L, 0L));
    }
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
