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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * <b>Diagnostic, single-tx RCA harness</b> (work/v2ctx-rca) — drives <em>one</em> target Conway
 * transaction through the production phase-2 ScriptContext builder, the exact way {@link
 * Phase2GenesisSoak} does, and dumps bean's built ScriptContext (+ the resolved inputs, redeemer,
 * peeled script) for a field-level diff against the node's {@code toPlutusTxInfo} (ctxdump).
 *
 * <p>It streams the ImmutableDB chunks from genesis, carrying the same full-output UTxO the soak
 * carries (Shelley-onward outputs via {@link LedgerValidator#entryOf}, consuming spent inputs on
 * valid txs), so the target tx's inputs/reference-inputs resolve to <em>exactly</em> the entries
 * the soak would feed the builder — letting us distinguish a builder shape bug (H1) from a wrong
 * carried-UTxO resolution (H2).
 *
 * <p>Args: {@code <immutableDir> <txIdHex> <outDir> [stopChunk]}. {@code stopChunk} bounds the scan
 * (the target's chunk index, found via a first pass) to avoid streaming the whole DB. Pure
 * diagnostic — never invoked by production.
 */
public final class V2CtxRcaMain {

  private V2CtxRcaMain() {}

  private static final HexFormat HEX = HexFormat.of();
  private static final int CONWAY_ARM = Era.CONWAY.blockArm();

  public static void main(String[] args) throws IOException {
    if (args.length >= 1 && args[0].equals("dumpEpochVec")) {
      // Diagnostic: print the EXACT V1/V2 cost vectors the soak's per-epoch table feeds the phase-2
      // validator for the epoch a given slot falls in — i.e. what
      // epochParams.costModels().forLanguage(0|1) returns AFTER the EpochCostModelTable CBOR
      // round-trip (encode→applyParameterChange→re-parse). The budget RCA diffs this against the
      // RAW vendored vector evalV1V2dep is fed, to prove whether the round-trip mutates the vector
      // (the suspected over-count source). usage: dumpEpochVec <network> <slot>
      EpochCostModelTable table = EpochCostModelTable.forNetwork(args[1].trim());
      if (table == null) {
        System.err.println("no vendored cost-model table for network " + args[1]);
        System.exit(2);
      }
      long slot = Long.parseLong(args[2].trim());
      var pp = table.forSlot(slot);
      for (int langId : new int[] {0, 1}) {
        var v = pp.costModels().forLanguage(langId);
        if (v.isEmpty()) {
          System.out.println("lang" + langId + ": (absent)");
          continue;
        }
        long[] vec = v.get();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vec.length; i++) {
          if (i > 0) {
            sb.append(',');
          }
          sb.append(vec[i]);
        }
        System.out.println("lang" + langId + " len=" + vec.length + " vec=" + sb);
      }
      return;
    }
    if (args.length >= 1 && args[0].equals("probeTx")) {
      // Diagnostic: scan a bounded chunk range, decoding blocks EXACTLY as the soak's observeChunk
      // does (bodySegments(slice.raw()) — NOT SegwitBlock.decode(raw).segments(), which the lean
      // scan used and which silently missed pre-Conway script txs in the budget RCA). Report
      // whether the target txid appears and, if found, emit its assembled tx + producer txids +
      // bean's per-redeemer ScriptContext. usage: probeTx <immutableDir> <txIdHex> <outDir>
      // <fromChunk> <toChunk>
      probeTxMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("lean")) {
      // Mode 5 (RAM-bounded): resolve ONLY the target tx's input/refInput producers — never carry
      // a genesis-scale UTxO. Two passes: (1) find the target, record its producer txids + chunk;
      // (2) re-scan up to that chunk collecting ONLY those producers' outputs into a tiny UTxO map,
      // then build bean's ScriptContext per redeemer. Identical entries to the soak (entryOf), but
      // O(#producers) heap instead of O(whole-chain). usage: lean <immutableDir> <txIdHex> <outDir>
      leanMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalTx")) {
      // Mode 7 (the soak-faithful per-tx verdict): decode a captured target tx + its producer txs
      // bean-side (the producers the strict node ctxdump cannot decode — the Conway/Babbage
      // empty-list leniency), build the resolved UTxO via the same LedgerValidator.entryOf the soak
      // uses, then run the PRODUCTION Phase2Validator.evaluateScripts against the EXACT per-epoch
      // deployed cost model (EpochCostModelTable.forSlot) at the block's enacted protocol major —
      // the byte-for-byte soak classification path. Reports per-redeemer pass/fail + the summed
      // budget vs each redeemer's declared exUnits. usage:
      //   evalTx <targetTx.hex-file> <producers.hex-file> <network> <slot> <protocolMajor>
      evalTxMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("wrapV2mint")) {
      // Mode 4: assemble a V2 MINT ScriptContext = Constr 0 [TxInfo, Constr 0 [B policyId]].
      // usage: wrapV2mint <txInfo.hex-file> <policyIdHex> <outFile>
      byte[] txInfo = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
      byte[] policy = HEX.parseHex(args[2].trim());
      byte[] purpose =
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.mintPurpose(policy);
      byte[] ctx =
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.scriptContextV1V2(
              txInfo, purpose);
      Files.writeString(Path.of(args[3]), HEX.formatHex(ctx) + "\n");
      System.out.println("wrapped V2 MINT ctx → " + args[3]);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV3")) {
      // Mode 6: apply a V3 script (1-arg: ctx) under bean's CEK against a supplied ScriptContext
      // and
      // print the consumed budget + per-category tally (enable with -Dcardano.bean.cek.tally=true),
      // for a cost-accounting diff vs ctxdump's `tally`. usage: evalV3 <scriptFlat.hex-file>
      // <ctx.hex-file>
      byte[] flat = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
      byte[] ctx = HEX.parseHex(Files.readString(Path.of(args[2])).trim());
      System.out.println(
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalV3OneArg(flat, ctx));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV3d")) {
      // Mode 6b: as evalV3 but with the DEPLOYED V3 cost vector (a comma-separated long list in a
      // file) — confirms the per-epoch deployed model the soak wires reproduces the node's budget.
      // usage: evalV3d <scriptFlat.hex-file> <ctx.hex-file> <v3vector.csv-file>
      byte[] flat = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
      byte[] ctx = HEX.parseHex(Files.readString(Path.of(args[2])).trim());
      String[] toks =
          Files.readString(Path.of(args[3])).trim().replaceAll("[\\[\\]\\s]", "").split(",");
      long[] v3 = new long[toks.length];
      for (int i = 0; i < toks.length; i++) {
        v3[i] = Long.parseLong(toks[i]);
      }
      System.out.println(
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalV3OneArgDeployed(
              flat, ctx, v3));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV2")) {
      // Mode 3: apply a V2 MINT/CERT script (2-arg convention: redeemer, ctx) under bean's CEK
      // against a supplied ScriptContext, to prove the context — not the CEK/decoder — is the
      // cause.
      // usage: evalV2 <scriptFlat.hex-file> <redeemerData.hex> <ctx.hex-file>
      evalV2Mode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV2spend")) {
      // Mode 3b: apply a V1/V2 SPEND script (3-arg: datum, redeemer, ctx) under bean's CEK against
      // a
      // supplied ScriptContext — reaches the spending validator's body (evalV2 only applies 2
      // args).
      // usage: evalV2spend <scriptFlat.hex-file> <datumData.hex> <redeemerData.hex> <ctx.hex-file>
      byte[] flat = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
      byte[] datum = HEX.parseHex(args[2].trim());
      byte[] redeemer = HEX.parseHex(args[3].trim());
      byte[] ctx = HEX.parseHex(Files.readString(Path.of(args[4])).trim());
      System.out.println(
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalV2ThreeArg(
              flat, datum, redeemer, ctx));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV1V2dep")) {
      // Mode 3c: the pre-Conway V1/V2 BUDGET RCA. Evaluate a V1/V2 script under the DEPLOYED koios
      // cost vector folded onto an explicit semantics variant (A for Alonzo/Babbage pv<9), with the
      // per-category tally — reproduces the all-era soak's pre-Conway over-count and pins the
      // diverging builtin. The Data args are applied in order (SPEND = datum,redeemer,ctx;
      // mint/cert/reward = redeemer,ctx).
      // usage: evalV1V2dep <scriptFlat.hex-file> <langId 0|1> <variant A|B|D> <vector.csv-file>
      //                    <ctx.hex-file> [<datum.hex>] [<redeemer.hex>]
      byte[] flat = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
      int langId = Integer.parseInt(args[2].trim());
      String variant = "VARIANT_" + args[3].trim().toUpperCase(java.util.Locale.ROOT);
      long[] vector = parseCsvLongs(Files.readString(Path.of(args[4])).trim());
      byte[] ctx = HEX.parseHex(Files.readString(Path.of(args[5])).trim());
      java.util.List<byte[]> argData = new ArrayList<>();
      // Optional datum + redeemer precede the ctx for a SPEND; for mint/cert/reward pass only the
      // redeemer (one extra positional arg) before the ctx, or none for a bare 1-arg apply.
      if (args.length > 6 && !args[6].isEmpty()) {
        argData.add(HEX.parseHex(args[6].trim())); // datum (SPEND) or redeemer (2-arg)
      }
      if (args.length > 7 && !args[7].isEmpty()) {
        argData.add(HEX.parseHex(args[7].trim())); // redeemer (SPEND 3-arg)
      }
      argData.add(ctx);
      System.out.println(
          com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalV1V2Deployed(
              flat, langId, vector, variant, argData));
      return;
    }
    if (args.length >= 1 && args[0].equals("producers")) {
      // Mode 2: capture the assembled raw tx CBOR of a comma-separated set of producer txids, for
      // ctxdump's FromProducers UTxO source (byte-exact node-side TxOut decode).
      // usage: producers <immutableDir> <txid,txid,...> <outFile> [stopChunk]
      producersMode(args);
      return;
    }
    if (args.length < 3) {
      System.err.println("usage: V2CtxRcaMain <immutableDir> <txIdHex> <outDir> [stopChunk]");
      System.err.println("       V2CtxRcaMain producers <immutableDir> <txid,..> <outFile> [stop]");
      System.exit(2);
    }
    Path immutableDir = Path.of(args[0]);
    byte[] targetTxId = HEX.parseHex(args[1]);
    Path outDir = Path.of(args[2]);
    int stopChunk = args.length > 3 ? Integer.parseInt(args[3]) : Integer.MAX_VALUE;
    Files.createDirectories(outDir);

    // The carried full-output UTxO — identical to Phase2GenesisSoak.utxo: every segwit-era valid
    // tx's outputs go in (resolved entries), spent inputs come out. So the target tx resolves the
    // same entries the soak feeds the builder.
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();

    List<Path> chunks = listChunks(immutableDir);
    System.out.printf(
        "scanning %d chunks for tx %s (stopChunk=%d)%n", chunks.size(), args[1], stopChunk);

    for (int ci = 0; ci < chunks.size() && ci <= stopChunk; ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      List<ImmutableChunk.BlockSlice> slices =
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes));
      for (ImmutableChunk.BlockSlice slice : slices) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue; // Byron — coin-only, not script-spendable; not carried by the soak either.
        }
        byte[] raw = slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = ConwayBlockBody.decode(block.segments(), arm < CONWAY_ARM);

        // Working view across the block so an intra-block input resolves (mirrors the soak's
        // OverlayUtxoMap), checking the target before consuming/producing each tx.
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          if (arm == CONWAY_ARM && java.util.Arrays.equals(bt.tx().txId(), targetTxId)) {
            System.out.printf("FOUND target in chunk %d, arm=%d, valid=%s%n", ci, arm, bt.valid());
            dump(bt, utxo, outDir, block);
            System.out.println("done — dumped to " + outDir);
            return;
          }
          // Carry the tx's UTxO transition exactly as the soak does (only valid txs produce
          // spendable outputs; an is_valid=false tx produces only its collateral return).
          if (bt.valid()) {
            for (Transaction.Input in : bt.tx().inputs()) {
              utxo.remove(in);
            }
            List<Transaction.Output> outs = bt.tx().outputs();
            for (int i = 0; i < outs.size(); i++) {
              utxo.put(
                  new Transaction.Input(bt.tx().txId(), i), LedgerValidator.entryOf(outs.get(i)));
            }
          }
        }
      }
      if (ci % 200 == 0) {
        System.out.printf("  chunk %d, carriedUtxo=%d%n", ci, utxo.size());
      }
    }
    System.err.println("target tx not found within scanned range");
    System.exit(1);
  }

  /** Build + dump the V2 ScriptContext for every Plutus redeemer of the target tx. */
  private static void dump(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> utxo,
      Path outDir,
      SegwitBlock block)
      throws IOException {
    Transaction tx = bt.tx();
    WitnessSet ws = bt.witnessSet();
    // The block's protocol major selects the PV-conditional ScriptContext translation — notably the
    // Conway bootstrap-phase (PV9) deposit drop on a deposit-carrying stake (de)registration's V3
    // TxCert Maybe Lovelace (cardano-ledger transTxCert; ScriptContextBuilder#txCertV3). Without it
    // a PV9 CERT validator sees Just where the node sees Nothing and errors.
    int protocolMajor =
        com.zw3rk.bean.consensus.PraosHeader.decode(block.header()).protocolMajor();
    // Diagnostic override: the block HEADER's protocol_version is the producer's advertised
    // version,
    // which can run ahead of the ENACTED ledger pvMajor that the node's transTxCert actually uses
    // (e.g. preprod's Conway bootstrap window — producers advertised 10 while the enacted pv was
    // still 9). -Dcardano.bean.rca.pvOverride lets the RCA pin the ledger pv to reproduce the node.
    String pvOverride = System.getProperty("cardano.bean.rca.pvOverride");
    if (pvOverride != null) {
      protocolMajor = Integer.parseInt(pvOverride.trim());
    }
    StringBuilder sb = new StringBuilder();
    sb.append("txid=").append(HEX.formatHex(tx.txId())).append('\n');
    sb.append("is_valid=").append(bt.valid()).append('\n');
    sb.append("protocolMajor=").append(protocolMajor).append('\n');
    sb.append("v1Scripts=")
        .append(ws.plutusV1Scripts().size())
        .append(" v2Scripts=")
        .append(ws.plutusV2Scripts().size())
        .append(" v3Scripts=")
        .append(ws.plutusV3Scripts().size())
        .append('\n');
    // Datum-witness inventory (a duplicate datum — same hash twice — over-counts txInfoData: the
    // node's TxDats is a Map keyed by hash and dedups, bean's plutusDatums() is a flat list).
    sb.append("datums(plutusDatums.size=").append(ws.plutusDatums().size()).append("):\n");
    java.util.Map<String, Integer> datumHashCount = new java.util.LinkedHashMap<>();
    for (byte[] d : ws.plutusDatums()) {
      String h = HEX.formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(d));
      datumHashCount.merge(h, 1, Integer::sum);
    }
    datumHashCount.forEach(
        (h, c) -> sb.append("  datumHash=").append(h).append(" count=").append(c).append('\n'));
    // Raw datum CBOR (the V1/V2 SPEND first arg) — needed by the evalV1V2dep budget RCA seam.
    for (byte[] d : ws.plutusDatums()) {
      sb.append("  datumCbor=").append(HEX.formatHex(d)).append('\n');
    }

    // Resolved inputs (what TxInfo.inputs encodes) — H2 evidence.
    sb.append("\n-- resolved inputs (sorted TxIn order) --\n");
    for (Transaction.Input in : ScriptContextBuilder.sortedInputs(tx.inputs())) {
      UtxoEntry e = utxo.get(in);
      sb.append("  in=")
          .append(HEX.formatHex(in.txId()))
          .append('#')
          .append(in.index())
          .append(" resolved=")
          .append(e != null);
      if (e != null) {
        sb.append(" coin=")
            .append(e.coin())
            .append(" payCred=")
            .append(
                e.paymentCredential() == null
                    ? "null"
                    : (e.paymentCredential().isScript() ? "script:" : "key:")
                        + HEX.formatHex(e.paymentCredential().hash()))
            .append(" assets=")
            .append(e.assets() == null ? "null" : "present")
            .append(" datum=")
            .append(e.datum() == null ? "none" : (e.datum().inline() != null ? "inline" : "hash"))
            .append(" refScript=")
            .append(e.referenceScriptHash() != null);
      }
      sb.append('\n');
    }
    sb.append("\n-- reference inputs --\n");
    for (Transaction.Input in : ScriptContextBuilder.sortedInputs(tx.referenceInputs())) {
      UtxoEntry e = utxo.get(in);
      sb.append("  refIn=")
          .append(HEX.formatHex(in.txId()))
          .append('#')
          .append(in.index())
          .append(" resolved=")
          .append(e != null);
      if (e != null) {
        sb.append(" refScript=").append(e.referenceScriptHash() != null);
      }
      sb.append('\n');
    }

    // The mint (a frequent suspect for a MINT-purpose deconstruction).
    sb.append("\n-- mint policies (sorted, the Mint RdmrPtr order) --\n");
    List<byte[]> policies = new ArrayList<>();
    for (var aid : tx.mint().quantities().keySet()) {
      if (policies.stream().noneMatch(p -> java.util.Arrays.equals(p, aid.policyId()))) {
        policies.add(aid.policyId());
      }
    }
    policies.sort(java.util.Arrays::compareUnsigned);
    for (int k = 0; k < policies.size(); k++) {
      sb.append("  [")
          .append(k)
          .append("] policy=")
          .append(HEX.formatHex(policies.get(k)))
          .append('\n');
    }

    sb.append("\n-- redeemers --\n");
    List<WitnessSet.Redeemer> rds = ws.redeemers();
    for (int i = 0; i < rds.size(); i++) {
      WitnessSet.Redeemer r = rds.get(i);
      sb.append("  redeemer[")
          .append(i)
          .append("] tag=")
          .append(r.tag())
          .append(" index=")
          .append(r.index())
          .append(" exUnits=(mem=")
          .append(r.exUnitsMem())
          .append(",steps=")
          .append(r.exUnitsSteps())
          .append(")\n");
    }

    // Build the V2 (and any-version) ScriptContext per redeemer, the production way.
    for (int i = 0; i < rds.size(); i++) {
      WitnessSet.Redeemer r = rds.get(i);
      WitnessSet.PlutusScript.Language lang = languageOf(r, ws, tx, utxo);
      sb.append("\n==== redeemer[")
          .append(i)
          .append("] tag=")
          .append(r.tag())
          .append(" lang=")
          .append(lang)
          .append(" ====\n");
      if (lang == null) {
        sb.append("  (no resolvable Plutus script for this redeemer)\n");
        continue;
      }
      try {
        // SlotTime: -Dcardano.bean.rca.network=<net> wires the network slot→POSIX conversion so the
        // validity-interval (POSIXTime) field of the ScriptContext matches the soak's byte-for-byte
        // (the soak ALWAYS wires SlotTime — the 8b228174 validRange→POSIX fix). Without it the
        // interval emits raw slots, which changes the ctx Data the script deconstructs → a
        // different
        // budget. For the pre-Conway BUDGET RCA the validRange size matters, so wire it.
        String rcaNet = System.getProperty("cardano.bean.rca.network");
        com.zw3rk.bean.ledger.conway.SlotTime slotTime =
            rcaNet == null ? null : com.zw3rk.bean.ledger.conway.SlotTime.forNetwork(rcaNet);
        byte[] ctx =
            ScriptContextBuilder.buildContext(lang, r, tx, ws, utxo, slotTime, protocolMajor);
        sb.append("  scriptContext=").append(HEX.formatHex(ctx)).append('\n');
        sb.append("  redeemerData=")
            .append(r.redeemerCbor() == null ? "" : HEX.formatHex(r.redeemerCbor()))
            .append('\n');
        // Also drive the FULL production application — the exact 3-arg (datum, redeemer, ctx) shape
        // Phase2Validator uses for a V1/V2 SPEND (the evalV2 harness mode only applies 2 args, so
        // it
        // never reaches a spending validator's body, which masked the VERIFY_ECDSA false-reject
        // this
        // harness root-caused). This is the faithful repro: peel the script, apply via
        // ScriptContextBuilder.apply, evaluate under bean's CEK — the PRODUCTION EVAL line below is
        // the authoritative per-redeemer verdict on the real validator body.
        sb.append("  PRODUCTION EVAL: ")
            .append(
                com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalRedeemerProduction(
                    lang, r, tx, ws, utxo, protocolMajor))
            .append('\n');
      } catch (RuntimeException e) {
        sb.append("  BUILD THREW: ").append(e).append('\n');
      }
    }

    // The peeled flat script(s) so the diff is reproducible (witness + resolved reference scripts).
    // All three Plutus languages — a V1/V3 tx's witness scripts must be dumped too (not just V2).
    sb.append("\n-- witness scripts (all langs, peeled flat) --\n");
    List<WitnessSet.PlutusScript> allWitScripts = new ArrayList<>();
    allWitScripts.addAll(ws.plutusV1Scripts());
    allWitScripts.addAll(ws.plutusV2Scripts());
    allWitScripts.addAll(ws.plutusV3Scripts());
    for (WitnessSet.PlutusScript s : allWitScripts) {
      sb.append("  lang=")
          .append(s.language())
          .append(" hash=")
          .append(HEX.formatHex(s.scriptHash()))
          .append(" flat=")
          .append(HEX.formatHex(Phase2Validator.peelToFlat(s.cbor())))
          .append('\n');
      Files.writeString(
          outDir.resolve("witscript-" + HEX.formatHex(s.scriptHash()) + ".flat"),
          HEX.formatHex(Phase2Validator.peelToFlat(s.cbor())) + "\n");
    }
    sb.append("\n-- reference scripts on resolved inputs/refInputs (peeled flat) --\n");
    java.util.List<Transaction.Input> all = new ArrayList<>(tx.inputs());
    all.addAll(tx.referenceInputs());
    for (Transaction.Input in : all) {
      UtxoEntry e = utxo.get(in);
      if (e != null && e.referenceScript() != null) {
        WitnessSet.PlutusScript s = e.referenceScript();
        sb.append("  in=")
            .append(HEX.formatHex(in.txId()))
            .append('#')
            .append(in.index())
            .append(" lang=")
            .append(s.language())
            .append(" hash=")
            .append(HEX.formatHex(s.scriptHash()))
            .append(" flat=")
            .append(HEX.formatHex(Phase2Validator.peelToFlat(s.cbor())))
            .append('\n');
        Files.writeString(
            outDir.resolve("refscript-" + HEX.formatHex(s.scriptHash()) + ".flat"),
            HEX.formatHex(Phase2Validator.peelToFlat(s.cbor())) + "\n");
      }
    }

    // Emit the target tx's assembled raw CBOR ([body, wits, isValid, aux/null]) for ctxdump, and
    // the set of producer txids ctxdump needs to rebuild the resolved UTxO byte-exactly.
    byte[] assembled = assembleTx(bt);
    Files.writeString(outDir.resolve("target-tx.hex"), HEX.formatHex(assembled) + "\n");
    java.util.LinkedHashSet<String> producerTxids = new java.util.LinkedHashSet<>();
    for (Transaction.Input in : tx.inputs()) {
      producerTxids.add(HEX.formatHex(in.txId()));
    }
    for (Transaction.Input in : tx.referenceInputs()) {
      producerTxids.add(HEX.formatHex(in.txId()));
    }
    for (Transaction.Input in : tx.collateral().inputs()) {
      producerTxids.add(HEX.formatHex(in.txId()));
    }
    Files.writeString(outDir.resolve("producer-txids.txt"), String.join(",", producerTxids) + "\n");
    sb.append("\n-- producer txids (for ctxdump producers mode) --\n")
        .append(String.join(",", producerTxids))
        .append('\n');

    Files.writeString(outDir.resolve("v2ctx-rca-" + HEX.formatHex(tx.txId()) + ".txt"), sb);
    System.out.print(sb);
  }

  /** Assemble the Conway tx wire CBOR {@code [body, wits, is_valid, aux/null]} from its parts. */
  private static byte[] assembleTx(ConwayBlockBody.BlockTransaction bt) {
    var w =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  /** Mode 2: capture assembled raw tx CBOR for a set of producer txids. */
  private static void producersMode(String[] args) throws IOException {
    Path immutableDir = Path.of(args[1]);
    java.util.Set<String> wanted = new java.util.HashSet<>(List.of(args[2].split(",")));
    Path outFile = Path.of(args[3]);
    int stopChunk = args.length > 4 ? Integer.parseInt(args[4]) : Integer.MAX_VALUE;
    StringBuilder out = new StringBuilder();
    int found = 0;
    List<Path> chunks = listChunks(immutableDir);
    System.out.printf("producers: scanning %d chunks for %d txids%n", chunks.size(), wanted.size());
    for (int ci = 0; ci < chunks.size() && ci <= stopChunk && found < wanted.size(); ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      List<ImmutableChunk.BlockSlice> slices =
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes));
      for (ImmutableChunk.BlockSlice slice : slices) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        byte[] raw = slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = ConwayBlockBody.decode(block.segments(), arm < CONWAY_ARM);
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          String id = HEX.formatHex(bt.tx().txId());
          if (wanted.contains(id)) {
            out.append(HEX.formatHex(assembleTx(bt))).append('\n');
            found++;
            System.out.printf("  captured producer %s (chunk %d, arm %d)%n", id, ci, arm);
          }
        }
      }
    }
    Files.writeString(outFile, out.toString());
    System.out.printf("producers: captured %d/%d → %s%n", found, wanted.size(), outFile);
  }

  /**
   * Diagnostic probe (budget RCA): scan a bounded chunk range decoding blocks EXACTLY as the soak's
   * {@code observeChunk} does — segments read via {@code bodySegments(slice.raw())} from the same
   * {@code blockSlices} iteration, not via {@code SegwitBlock.decode(raw).segments()} (the lean
   * scan silently failed to find pre-Conway script txs that way). When the target txid is found,
   * collect its producer outputs (inputs ∪ refInputs ∪ collateral) within the range and drive the
   * production {@link #dump}; also confirms presence + decoded txid. usage: probeTx
   * &lt;immutableDir&gt; &lt;txIdHex&gt; &lt;outDir&gt; &lt;fromChunk&gt; &lt;toChunk&gt;.
   */
  private static void probeTxMode(String[] args) throws IOException {
    Path immutableDir = Path.of(args[1]);
    byte[] targetTxId = HEX.parseHex(args[2]);
    Path outDir = Path.of(args[3]);
    int fromChunk = Integer.parseInt(args[4].trim());
    int toChunk = Integer.parseInt(args[5].trim());
    Files.createDirectories(outDir);
    List<Path> chunks = listChunks(immutableDir);

    // Pass 1: locate the target in [fromChunk, toChunk], recording the producer txids it needs.
    int targetChunk = -1;
    ConwayBlockBody.BlockTransaction targetBt = null;
    SegwitBlock targetBlock = null;
    java.util.Set<String> wantedProducers = new java.util.HashSet<>();
    long scanned = 0;
    outer:
    for (int ci = fromChunk; ci <= toChunk && ci < chunks.size(); ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      for (ImmutableChunk.BlockSlice slice :
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes))) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        SegwitBlock block =
            SegwitBlock.decode(slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
        // Decode the body the SOAK way: from the raw slice, skipping the header — the lean path's
        // SegwitBlock.decode(raw).segments() route is what failed to surface these txs.
        ConwayBlockBody body =
            ConwayBlockBody.decode(soakBodySegments(slice.raw()), arm < CONWAY_ARM);
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          scanned++;
          if (java.util.Arrays.equals(bt.tx().txId(), targetTxId)) {
            targetChunk = ci;
            targetBt = bt;
            targetBlock = block;
            Transaction tx = bt.tx();
            for (Transaction.Input in : tx.inputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            for (Transaction.Input in : tx.referenceInputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            for (Transaction.Input in : tx.collateral().inputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            System.out.printf(
                "FOUND target in chunk %d (arm %d), valid=%s, %d producers, scanned=%d txs%n",
                ci, arm, bt.valid(), wantedProducers.size(), scanned);
            break outer;
          }
        }
      }
    }
    if (targetBt == null) {
      System.out.printf(
          "target NOT found in chunks [%d,%d] (scanned %d txs)%n", fromChunk, toChunk, scanned);
      System.exit(1);
    }

    // Pass 2: resolve the producers' outputs within [fromChunk, targetChunk].
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int ci = fromChunk; ci <= targetChunk; ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      for (ImmutableChunk.BlockSlice slice :
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes))) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        ConwayBlockBody body =
            ConwayBlockBody.decode(soakBodySegments(slice.raw()), arm < CONWAY_ARM);
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          if (bt.valid() && wantedProducers.contains(HEX.formatHex(bt.tx().txId()))) {
            List<Transaction.Output> outs = bt.tx().outputs();
            for (int i = 0; i < outs.size(); i++) {
              utxo.put(
                  new Transaction.Input(bt.tx().txId(), i), LedgerValidator.entryOf(outs.get(i)));
            }
          }
        }
      }
    }
    System.out.printf("resolved %d producer outputs%n", utxo.size());
    dump(targetBt, utxo, outDir, targetBlock);
    System.out.println("done — dumped to " + outDir);
  }

  /**
   * The all-era segwit body segments {@code [bodies, witnessSets, aux, invalid?]} read DIRECTLY
   * from the raw {@code [arm, [header, …]]} slice — a verbatim copy of {@link
   * com.zw3rk.bean.node.replay.Phase2GenesisSoak}'s {@code bodySegments}, so the probe
   * decodes blocks byte-identically to the soak (and thus computes the same txids it logged).
   */
  private static List<byte[]> soakBodySegments(MemorySegment block) {
    com.zw3rk.bean.cbor.CborReader r = new com.zw3rk.bean.cbor.CborReader(block);
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm
    long n = r.readArrayHeader(); // [header, bodies, witnessSets, aux, invalid?]
    List<byte[]> segments = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      MemorySegment item = r.readRawItem();
      if (i >= 1) {
        segments.add(item.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      }
    }
    return segments;
  }

  /**
   * Mode 7 (soak-faithful per-tx verdict): decode a captured target tx + its producer txs
   * <em>bean-side</em> and run the production {@link
   * com.zw3rk.bean.ledger.conway.Phase2Validator} over it against the exact per-epoch
   * deployed cost model — exactly as {@link Phase2GenesisSoak} does. This is the authoritative
   * answer to "what does the soak classify this tx as?", reproducible offline from the captured
   * artifacts (the producers the strict node ctxdump rejects on the Conway/Babbage empty-list
   * leniency decode the same byte-for-byte through bean's lenient decoder).
   *
   * <p>Args: {@code <targetTx.hex-file> <producers.hex-file> <network> <slot> <protocolMajor>}. The
   * producer file is one assembled producing-tx hex per line ({@code [body, wits, isValid, aux]} as
   * {@link #assembleTx} writes it). The resolved UTxO is built from every producer's outputs via
   * {@link LedgerValidator#entryOf} — identical entries to the soak's carried map.
   */
  private static void evalTxMode(String[] args) throws IOException {
    byte[] targetCbor = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
    List<String> prodLines = Files.readAllLines(Path.of(args[2]));
    String network = args[3].trim();
    long slot = Long.parseLong(args[4].trim());
    int protocolMajor = Integer.parseInt(args[5].trim());

    // Resolve the producers' outputs into a tiny UTxO, byte-identically to the soak (entryOf).
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (String line : prodLines) {
      if (line.isBlank()) {
        continue;
      }
      var dt =
          com.zw3rk.bean.ledger.conway.ConwayTx.decodeTransaction(HEX.parseHex(line.trim()));
      List<Transaction.Output> outs = dt.body().outputs();
      for (int i = 0; i < outs.size(); i++) {
        utxo.put(new Transaction.Input(dt.body().txId(), i), LedgerValidator.entryOf(outs.get(i)));
      }
    }

    var target = com.zw3rk.bean.ledger.conway.ConwayTx.decodeTransaction(targetCbor);
    Transaction tx = target.body();
    WitnessSet ws = target.witnessSet();

    // The exact per-epoch deployed cost model the soak feeds (the vendored koios table), and the
    // network SlotTime for the validity-interval POSIX conversion — the soak's wiring.
    EpochCostModelTable table = EpochCostModelTable.forNetwork(network);
    com.zw3rk.bean.ledger.conway.ProtocolParams pparams =
        table != null ? table.forSlot(slot) : null;
    com.zw3rk.bean.ledger.conway.SlotTime slotTime =
        com.zw3rk.bean.ledger.conway.SlotTime.forNetwork(network);

    System.out.printf(
        "txid=%s is_valid=%s slot=%d pv=%d redeemers=%d%n",
        HEX.formatHex(tx.txId()), target.valid(), slot, protocolMajor, ws.redeemers().size());

    // Dump each redeemer's production-built context (the EXACT bytes evaluateScripts feeds the CEK)
    // so the per-redeemer budget can be cross-checked against the canonical node tally on the SAME
    // context — isolating a context-reconstruction delta from a redeemer-dedup delta.
    List<WitnessSet.Redeemer> reds = ws.redeemers();
    for (int i = 0; i < reds.size(); i++) {
      WitnessSet.Redeemer rd = reds.get(i);
      WitnessSet.PlutusScript sc =
          com.zw3rk.bean.ledger.conway.Phase2Validator.resolveScriptForRedeemer(
              rd, tx, ws, utxo);
      if (sc == null) {
        System.out.printf("  redeemer[%d] tag=%s idx=%d — no script%n", i, rd.tag(), rd.index());
        continue;
      }
      byte[] ctx =
          com.zw3rk.bean.ledger.conway.ScriptContextBuilder.buildContext(
              sc.language(), rd, tx, ws, utxo, slotTime, protocolMajor);
      System.out.printf(
          "  redeemer[%d] tag=%s idx=%d declared(mem=%d,cpu=%d) ctxhash=%s%n",
          i,
          rd.tag(),
          rd.index(),
          rd.exUnitsMem(),
          rd.exUnitsSteps(),
          HEX.formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(ctx)).substring(0, 16));
      System.out.printf("    ctx=%s%n", HEX.formatHex(ctx));
    }

    // The PRODUCTION soak path: Phase2Validator.evaluateScripts (restricting mode, per-redeemer
    // declared exUnits ceiling) — its boolean verdict is what Phase2GenesisSoak.classify compares
    // to the chain's is_valid.
    com.zw3rk.bean.ledger.conway.Phase2Validator.Result r =
        com.zw3rk.bean.ledger.conway.Phase2Validator.evaluateScripts(
            tx, ws, pparams, utxo, slotTime, protocolMajor);
    System.out.printf(
        "SOAK VERDICT: bean valid=%s  (chain is_valid=%s) → %s%n",
        r.valid(),
        target.valid(),
        r.valid() == target.valid() ? "MATCH" : (r.valid() ? "DANGEROUS" : "SAFE-DIRECTION"));
    System.out.println("failed redeemers: " + r.failedRedeemers());
    if (!r.errors().isEmpty()) {
      System.out.println("errors:");
      for (String e : r.errors()) {
        System.out.println("  - " + e);
      }
    }
  }

  /**
   * Mode 5 (RAM-bounded): build bean's ScriptContext for a single tx WITHOUT carrying the
   * whole-chain UTxO. Pass 1 finds the target and records the producer txids of its inputs,
   * reference-inputs and collateral; pass 2 re-scans (bounded by the target's chunk) collecting
   * ONLY those producers' outputs (via {@link LedgerValidator#entryOf}, byte-identical to what the
   * soak feeds), then drives the production builder. Heap is O(#producers + #blockTxs), not O(whole
   * UTxO) — safe on a tight box.
   */
  private static void leanMode(String[] args) throws IOException {
    if (args.length < 4) {
      System.err.println("usage: V2CtxRcaMain lean <immutableDir> <txIdHex> <outDir>");
      System.exit(2);
    }
    Path immutableDir = Path.of(args[1]);
    byte[] targetTxId = HEX.parseHex(args[2]);
    Path outDir = Path.of(args[3]);
    Files.createDirectories(outDir);

    List<Path> chunks = listChunks(immutableDir);

    // ---- Pass 1: locate the target, collect the txids whose outputs it spends/references. ----
    int targetChunk = -1;
    ConwayBlockBody.BlockTransaction targetBt = null;
    java.util.Set<String> wantedProducers = new java.util.HashSet<>();
    SegwitBlock targetBlock = null;
    outer:
    for (int ci = 0; ci < chunks.size(); ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      List<ImmutableChunk.BlockSlice> slices =
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes));
      for (ImmutableChunk.BlockSlice slice : slices) {
        int arm = slice.eraTag();
        // Accept every Shelley-era+ arm (Alonzo arm 5 / Babbage arm 6 / Conway arm 7), not just
        // Conway: the pre-Conway phase-2 budget RCA targets Alonzo (PlutusV1) / Babbage
        // (PlutusV1/V2)
        // script txs, which live in the pre-Conway arms. Decode with the pre-Conway flag (arm <
        // CONWAY_ARM) so the era-appropriate tx layout is parsed — mirrors pass-2 below.
        if (arm < 2) {
          continue;
        }
        byte[] raw = slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = ConwayBlockBody.decode(block.segments(), arm < CONWAY_ARM);
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          if (java.util.Arrays.equals(bt.tx().txId(), targetTxId)) {
            targetChunk = ci;
            targetBt = bt;
            targetBlock = block;
            Transaction tx = bt.tx();
            for (Transaction.Input in : tx.inputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            for (Transaction.Input in : tx.referenceInputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            for (Transaction.Input in : tx.collateral().inputs()) {
              wantedProducers.add(HEX.formatHex(in.txId()));
            }
            System.out.printf(
                "FOUND target in chunk %d, valid=%s, %d producer txids%n",
                ci, bt.valid(), wantedProducers.size());
            break outer;
          }
        }
      }
      if (ci % 500 == 0) {
        System.out.printf("  pass1 chunk %d%n", ci);
      }
    }
    if (targetBt == null) {
      System.err.println("target tx not found");
      System.exit(1);
    }

    // ---- Pass 2: resolve ONLY the wanted producers' outputs into a tiny UTxO map. ----
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int ci = 0; ci <= targetChunk; ci++) {
      byte[] chunkBytes = Files.readAllBytes(chunks.get(ci));
      List<ImmutableChunk.BlockSlice> slices =
          ImmutableChunk.blockSlices(MemorySegment.ofArray(chunkBytes));
      for (ImmutableChunk.BlockSlice slice : slices) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        byte[] raw = slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = ConwayBlockBody.decode(block.segments(), arm < CONWAY_ARM);
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          if (!bt.valid()) {
            continue;
          }
          String id = HEX.formatHex(bt.tx().txId());
          if (wantedProducers.contains(id)) {
            List<Transaction.Output> outs = bt.tx().outputs();
            for (int i = 0; i < outs.size(); i++) {
              utxo.put(
                  new Transaction.Input(bt.tx().txId(), i), LedgerValidator.entryOf(outs.get(i)));
            }
          }
        }
      }
      if (ci % 500 == 0) {
        System.out.printf("  pass2 chunk %d, resolvedOutputs=%d%n", ci, utxo.size());
      }
    }
    System.out.printf("resolved %d producer outputs%n", utxo.size());
    dump(targetBt, utxo, outDir, targetBlock);
    System.out.println("done — dumped to " + outDir);
  }

  /**
   * The Plutus language of the script that resolves for this redeemer, or null if none. Considers
   * BOTH witness scripts and reference scripts on the resolved inputs/reference-inputs — many real
   * V3 validators ship as reference scripts (the witness set carries no Plutus script at all), so a
   * witness-only check returns null for an otherwise valid redeemer.
   */
  private static WitnessSet.PlutusScript.Language languageOf(
      WitnessSet.Redeemer r,
      WitnessSet ws,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo) {
    if (!ws.plutusV3Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V3;
    }
    if (!ws.plutusV2Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V2;
    }
    if (!ws.plutusV1Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V1;
    }
    // Fall back to a reference script's language (inputs + reference inputs).
    List<Transaction.Input> all = new ArrayList<>(tx.inputs());
    all.addAll(tx.referenceInputs());
    for (Transaction.Input in : all) {
      UtxoEntry e = utxo.get(in);
      if (e != null && e.referenceScript() != null) {
        return e.referenceScript().language();
      }
    }
    return null;
  }

  /**
   * Mode 3: apply a V2 MINT/CERT script (2-arg: redeemer, ctx) under bean's CEK against a supplied
   * ScriptContext, printing success/error. Proves the context — not the CEK/flat-decoder — is the
   * root cause: the SAME script + SAME redeemer run against bean's context fails and against the
   * node's context succeeds.
   */
  private static void evalV2Mode(String[] args) throws IOException {
    byte[] flat = HEX.parseHex(Files.readString(Path.of(args[1])).trim());
    byte[] redeemerData = HEX.parseHex(args[2].trim());
    byte[] ctx = HEX.parseHex(Files.readString(Path.of(args[3])).trim());
    System.out.println(
        com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge.evalV2TwoArg(
            flat, redeemerData, ctx));
  }

  /** Parse a comma- or whitespace-separated list of longs (the evalV1V2dep cost vector file). */
  private static long[] parseCsvLongs(String s) {
    String[] toks = s.split("[,\\s]+");
    java.util.List<Long> out = new ArrayList<>();
    for (String t : toks) {
      if (!t.isEmpty()) {
        out.add(Long.parseLong(t.trim()));
      }
    }
    long[] arr = new long[out.size()];
    for (int i = 0; i < arr.length; i++) {
      arr[i] = out.get(i);
    }
    return arr;
  }

  private static List<Path> listChunks(Path immutableDir) throws IOException {
    List<Path> chunks = new ArrayList<>();
    try (var stream = Files.list(immutableDir)) {
      stream
          .filter(p -> p.getFileName().toString().endsWith(".chunk"))
          .sorted()
          .forEach(chunks::add);
    }
    return chunks;
  }
}
