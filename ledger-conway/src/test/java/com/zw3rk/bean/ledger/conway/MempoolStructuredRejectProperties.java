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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/**
 * T20 / F10 — the <b>edge</b> contract of the structured-reject model: every rejection bean's
 * mempool produces for a <em>ledger</em> reason must carry a structured {@link ConwayApplyTxErr}
 * that survives {@link HardForkApplyTxErrCodec#encode} → {@link
 * HardForkApplyTxErrCodec#decodeFirst} <b>value-equal</b>, so the {@code MsgRejectTx} a client
 * receives is a real {@code HardForkApplyTxErr} and not a CBOR text string that breaks cardano-cli
 * (#42(B)).
 *
 * <p>Every scenario is driven through the <b>real admission path</b> — {@link
 * Mempool#admit(byte[])} over hand-built standalone transaction CBOR — rather than by constructing
 * {@link ConwayApplyTxErr} values in isolation. That is the point: a rule that rejects with a
 * message only (as phase-2 did before this test) is invisible to a codec-level round-trip test, and
 * shows up only when the rejection is produced by the code the node actually runs.
 *
 * <p><b>Value equality.</b> {@link #valueEqual} walks the record components structurally ({@code
 * byte[]} by content, lists element-wise), because {@code ConwayApplyTxErr} records hold arrays and
 * so inherit reference equality from {@code Record.equals}. The re-encode assertion is the
 * belt-and-braces half: the decoded failure must encode back to byte-identical wire, which catches
 * any field the structural walk cannot see.
 *
 * <p><b>Justified exclusions</b> ({@link #EXCLUDED_REASONS}) — rejections for which no faithful
 * Conway predicate failure exists, so emitting one would be inventing a verdict a stock node never
 * produces. Each is a <em>bean-local</em> refusal, not a ledger rule:
 *
 * <ul>
 *   <li>{@code "Plutus scripts/redeemers are not yet supported"} — the relaxed / enforcement-off
 *       posture in which bean cannot determine a phase-2 outcome at all. Upstream has no
 *       "undetermined" failure; the node either evaluates the scripts or does not see the tx.
 *       Unreachable in the production posture (this property runs in it).
 *   <li>{@code "phase-2 evaluation error: …"} — an internal failure of bean's evaluator (not of the
 *       scripts). Upstream's nearest neighbour is {@code CollectErrors}, which reports specific
 *       script-input collection failures; emitting it for an arbitrary internal error would assert
 *       a cause bean has not established.
 *   <li>{@code "too many vkey witnesses"} — bean's POOL-2 per-tx verification cap. A pure
 *       mempool-DoS bound with no counterpart in the LEDGER rules.
 *   <li>{@code "metadatum text/byte string N > 64 bytes"} — TX-21, the Conway {@code .size(0..64)}
 *       metadatum leaf bound. Upstream enforces this in the <b>decoder</b> ({@code Metadatum}'s
 *       {@code DecCBOR}), not in UTXOW: {@code validateTxAuxData} = {@code validateAlonzoTxAuxData}
 *       only checks the aux-data <em>scripts</em> (cardano-ledger a8202cd7, {@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:363}). A stock node answers such a
 *       submission with a CBOR deserialise failure, never with an {@code ApplyTxErr}, so there is
 *       no structured form to emit.
 * </ul>
 */
class MempoolStructuredRejectProperties {

  /** Reason prefixes with no faithful Conway predicate failure — see the class javadoc. */
  private static final List<String> EXCLUDED_REASONS =
      List.of(
          "Plutus scripts/redeemers are not yet supported",
          "phase-2 evaluation error:",
          "too many vkey witnesses",
          "metadatum byte string",
          "metadatum text string");

  /**
   * One rejecting transaction shape per rule the mempool can trip. The {@code excluded} ones are
   * generated too: an exclusion has to be shown to be REACHED, otherwise {@link #EXCLUDED_REASONS}
   * is an untested escape hatch that could quietly start swallowing a real ledger rejection.
   */
  private enum Rule {
    MISSING_INPUT(false),
    EMPTY_INPUT_SET(false),
    FEE_TOO_SMALL(false),
    VALUE_NOT_CONSERVED(false),
    OUTSIDE_VALIDITY_INTERVAL(false),
    OUTPUT_ON_WRONG_NETWORK(false),
    PLUTUS_SCRIPT_FAILS(false),
    PLUTUS_WITHOUT_COLLATERAL(false),
    AUX_DATA_HASH_MISMATCH(false),
    AUX_DATA_HASH_WITHOUT_DATA(false),
    AUX_DATA_WITHOUT_HASH(false),
    /** Excluded: upstream rejects this in the decoder, not in UTXOW (see the class javadoc). */
    METADATUM_TOO_LARGE(true),
    /** Excluded: bean's POOL-2 verification cap, not a LEDGER rule. */
    TOO_MANY_VKEY_WITNESSES(true),
    /** Excluded: the enforcement-off posture, where bean determines no phase-2 outcome at all. */
    PHASE2_ENFORCEMENT_DISABLED(true);

    private final boolean excluded;

    Rule(boolean excluded) {
      this.excluded = excluded;
    }

    boolean excluded() {
      return excluded;
    }
  }

  @Provide
  Arbitrary<Rule> rules() {
    return Arbitraries.of(Rule.values());
  }

  @Property(tries = 200)
  void everyMempoolRejectionCarriesARoundTrippableStructuredError(
      @ForAll("rules") Rule rule, @ForAll @IntRange(min = 0, max = 7) int seed) {
    Fixture fixture = build(rule, seed);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            fixture.mempool().admit(fixture.tx()),
            () -> rule + " (seed " + seed + ") must be rejected by the mempool");

    if (rule.excluded()) {
      assertTrue(
          EXCLUDED_REASONS.stream().anyMatch(p -> rejected.reason().contains(p)),
          () ->
              rule
                  + " is declared an exclusion but rejected with an undocumented reason: "
                  + rejected.reason());
      return;
    }

    ConwayApplyTxErr structured =
        rejected
            .structured()
            .orElseThrow(
                () ->
                    new AssertionError(
                        rule
                            + " (seed "
                            + seed
                            + ") degraded to a text-only rejection: \""
                            + rejected.reason()
                            + "\" — every ledger rejection must carry a ConwayApplyTxErr"));

    byte[] wire = HardForkApplyTxErrCodec.encode(structured);
    assertEquals(4, (wire[0] & 0xFF) >> 5, () -> rule + ": the reject reason must be a CBOR array");
    ConwayApplyTxErr decoded =
        HardForkApplyTxErrCodec.decodeFirst(wire)
            .orElseThrow(
                () ->
                    new AssertionError(
                        rule
                            + ": "
                            + structured.getClass().getSimpleName()
                            + " encodes to a shape HardForkApplyTxErrCodec cannot decode back"));
    assertEquals(
        structured.getClass(),
        decoded.getClass(),
        () -> rule + ": round-trip changed the failure type");
    assertTrue(
        valueEqual(structured, decoded),
        () -> rule + ": round-trip lost a value — " + structured + " != " + decoded);
    assertArrayEquals(
        wire,
        HardForkApplyTxErrCodec.encode(decoded),
        () -> rule + ": the decoded failure does not re-encode byte-identically");
  }

  // ── structural value equality ─────────────────────────────────────────────────────────────

  /**
   * Deep value equality over records, lists and {@code byte[]} — what record {@code equals} is not.
   */
  private static boolean valueEqual(Object a, Object b) {
    if (a == null || b == null) {
      return a == b;
    }
    if (a.getClass() != b.getClass()) {
      return false;
    }
    if (a instanceof byte[] left) {
      return Arrays.equals(left, (byte[]) b);
    }
    if (a instanceof List<?> left) {
      List<?> right = (List<?>) b;
      if (left.size() != right.size()) {
        return false;
      }
      for (int i = 0; i < left.size(); i++) {
        if (!valueEqual(left.get(i), right.get(i))) {
          return false;
        }
      }
      return true;
    }
    if (a.getClass().isRecord()) {
      for (RecordComponent component : a.getClass().getRecordComponents()) {
        try {
          if (!valueEqual(component.getAccessor().invoke(a), component.getAccessor().invoke(b))) {
            return false;
          }
        } catch (ReflectiveOperationException e) {
          throw new AssertionError("cannot read record component " + component, e);
        }
      }
      return true;
    }
    return a.equals(b);
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────

  /** A mempool plus the standalone transaction CBOR to submit to it. */
  private record Fixture(Mempool mempool, byte[] tx) {}

  private static final int NETWORK = 0;
  private static final long MAX_BYTES = 1 << 20;

  /** Fee-bearing params (the min-fee rule binds); no collateral percentage, no size/value caps. */
  private static final ProtocolParams FEES = new ProtocolParams(44, 155_381);

  /** Params with every economic rule switched off, so a scenario trips only its own rule. */
  private static final ProtocolParams FREE = new ProtocolParams(0, 0);

  private static Fixture build(Rule rule, int seed) {
    return switch (rule) {
      case MISSING_INPUT -> {
        Transaction.Input in = input(0x10 + seed, seed);
        yield new Fixture(
            mempool(Map.of(), FREE, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, 1_000_000)).fee(0).build(), noWits(), null));
      }
      case EMPTY_INPUT_SET ->
          new Fixture(
              mempool(Map.of(), FREE, -1),
              standalone(
                  body().inputs().outputs(out(NETWORK, 1_000_000 + seed)).fee(0).build(),
                  noWits(),
                  null));
      case FEE_TOO_SMALL -> {
        Transaction.Input in = input(0x20 + seed, 0);
        long coin = 10_000_000L + seed;
        yield new Fixture(
            mempool(utxo(in, coin), FEES, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin)).fee(0).build(), noWits(), null));
      }
      case VALUE_NOT_CONSERVED -> {
        Transaction.Input in = input(0x30 + seed, 0);
        long coin = 5_000_000L;
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin + 1 + seed)).fee(0).build(),
                noWits(),
                null));
      }
      case OUTSIDE_VALIDITY_INTERVAL -> {
        Transaction.Input in = input(0x40 + seed, 0);
        long coin = 5_000_000L;
        Mempool mempool = mempool(utxo(in, coin), FREE, -1);
        mempool.setCurrentSlot(1_000 + seed);
        yield new Fixture(
            mempool,
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin)).fee(0).ttl(10 + seed).build(),
                noWits(),
                null));
      }
      case OUTPUT_ON_WRONG_NETWORK -> {
        Transaction.Input in = input(0x50 + seed, 0);
        long coin = 5_000_000L;
        yield new Fixture(
            mempool(utxo(in, coin), FREE, NETWORK),
            standalone(body().inputs(in).outputs(out(1, coin)).fee(0).build(), noWits(), null));
      }
      case PLUTUS_SCRIPT_FAILS -> plutus("(program 1.0.0 (lam ctx (error)))", true, seed, true);
      case PLUTUS_WITHOUT_COLLATERAL ->
          plutus("(program 1.0.0 (lam ctx (con unit ())))", false, seed, true);
      case PHASE2_ENFORCEMENT_DISABLED ->
          // The same failing script with enforcement off: bean determines no outcome at all, so it
          // refuses with the one phase-2 reason that has no ledger counterpart.
          plutus("(program 1.0.0 (lam ctx (error)))", true, seed, false);
      case TOO_MANY_VKEY_WITNESSES -> {
        Transaction.Input in = input(0xD0 + seed, 0);
        long coin = 5_000_000L;
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin)).fee(0).build(),
                vkeyWits(1025), // MAX_WITNESSES + 1
                null));
      }
      case AUX_DATA_HASH_MISMATCH -> {
        Transaction.Input in = input(0x60 + seed, 0);
        long coin = 5_000_000L;
        byte[] aux = metadata(seed, 7);
        byte[] wrongHash = Blake2b.hash256(new byte[] {(byte) seed});
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin)).fee(0).auxHash(wrongHash).build(),
                noWits(),
                aux));
      }
      case AUX_DATA_HASH_WITHOUT_DATA -> {
        Transaction.Input in = input(0x70 + seed, 0);
        long coin = 5_000_000L;
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body()
                    .inputs(in)
                    .outputs(out(NETWORK, coin))
                    .fee(0)
                    .auxHash(Blake2b.hash256(new byte[] {(byte) (0x80 + seed)}))
                    .build(),
                noWits(),
                null));
      }
      case AUX_DATA_WITHOUT_HASH -> {
        Transaction.Input in = input(0x90 + seed, 0);
        long coin = 5_000_000L;
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body().inputs(in).outputs(out(NETWORK, coin)).fee(0).build(),
                noWits(),
                metadata(seed, 3)));
      }
      case METADATUM_TOO_LARGE -> {
        Transaction.Input in = input(0xA0 + seed, 0);
        long coin = 5_000_000L;
        byte[] aux = oversizedMetadata(seed);
        yield new Fixture(
            mempool(utxo(in, coin), FREE, -1),
            standalone(
                body()
                    .inputs(in)
                    .outputs(out(NETWORK, coin))
                    .fee(0)
                    .auxHash(Blake2b.hash256(aux))
                    .build(),
                noWits(),
                aux));
      }
    };
  }

  /**
   * A Plutus fixture: one script-locked input spent with a SPEND redeemer. {@code withCollateral}
   * pledges the vkey-locked collateral every redeemers-bearing transaction owes (BEAN-AR2-02);
   * omitting it trips {@code NoCollateralInputs} instead.
   */
  private static Fixture plutus(
      String program, boolean withCollateral, int seed, boolean enforcePhase2) {
    UplcAst.Program parsed = UplcParser.toDeBruijn(UplcParser.parse(program));
    // NDC-2: a script's bytes are ONE CBOR byte string around the flat (P-PEEL); UTXOW's script
    // well-formedness (Babbage Rules/Utxow.hs:249-290) now refuses raw flat as MalformedScripts
    // before phase 2 is reached, which would hide the reasons this property is about.
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new CborWriter().writeBytes(UplcFlatEncoder.encode(parsed)).toByteArray());
    Transaction.Input in = input(0xB0 + seed, 0);
    Transaction.Input collateral = input(0xCC, seed);
    long coin = 5_000_000L;
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, new UtxoEntry(coin, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Body body = body().inputs(in).outputs(out(NETWORK, coin)).fee(0);
    if (withCollateral) {
      body.collateral(collateral);
    }
    Mempool mempool = mempool(utxo, FREE, -1);
    mempool.setPhase2Enforce(enforcePhase2);
    return new Fixture(mempool, standalone(body.build(), plutusWits(script), null));
  }

  private static Mempool mempool(
      Map<Transaction.Input, UtxoEntry> utxo, ProtocolParams pparams, int networkId) {
    return new Mempool(new HashMap<>(utxo), pparams, networkId, MAX_BYTES);
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(Transaction.Input in, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  // ── CBOR construction ─────────────────────────────────────────────────────────────────────

  /** A transaction_body map, emitted in ascending key order. */
  private static final class Body {
    private final TreeMap<Long, byte[]> fields = new TreeMap<>();

    Body inputs(Transaction.Input... inputs) {
      CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
      for (Transaction.Input in : inputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
      fields.put(0L, w.toByteArray());
      return this;
    }

    Body outputs(byte[]... outputs) {
      CborWriter w = new CborWriter().writeArrayHeader(outputs.length);
      for (byte[] o : outputs) {
        w.writeEncoded(o);
      }
      fields.put(1L, w.toByteArray());
      return this;
    }

    Body fee(long fee) {
      fields.put(2L, new CborWriter().writeUInt(fee).toByteArray());
      return this;
    }

    Body ttl(long slot) {
      fields.put(3L, new CborWriter().writeUInt(slot).toByteArray());
      return this;
    }

    Body auxHash(byte[] hash) {
      fields.put(7L, new CborWriter().writeBytes(hash).toByteArray());
      return this;
    }

    Body collateral(Transaction.Input... inputs) {
      CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
      for (Transaction.Input in : inputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
      fields.put(13L, w.toByteArray());
      return this;
    }

    byte[] build() {
      CborWriter w = new CborWriter().writeMapHeader(fields.size());
      fields.forEach((key, value) -> w.writeUInt(key).writeEncoded(value));
      return w.toByteArray();
    }
  }

  private static Body body() {
    return new Body();
  }

  /** A Babbage-form output {@code {0: address, 1: coin}} on {@code networkId}. */
  private static byte[] out(int networkId, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address(networkId))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A witness set carrying {@code count} distinct (unverified) vkey witnesses — key 0. */
  private static byte[] vkeyWits(int count) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      byte[] vkey = filled(32, 0x01);
      vkey[0] = (byte) i;
      vkey[1] = (byte) (i >> 8);
      w.writeArrayHeader(2).writeBytes(vkey).writeBytes(filled(64, 0x02));
    }
    return w.toByteArray();
  }

  private static byte[] noWits() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** A witness set carrying one V3 script (key 7) and one SPEND redeemer (key 5, Conway map). */
  private static byte[] plutusWits(WitnessSet.PlutusScript script) {
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(10_000_000) // ex_units memory
            .writeUInt(10_000_000) // ex_units steps
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(5)
        .writeEncoded(redeemers)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  /** Shelley-form auxiliary data: a bare {@code {label: metadatum}} metadata map. */
  private static byte[] metadata(int seed, int label) {
    return new CborWriter().writeMapHeader(1).writeUInt(label).writeUInt(seed).toByteArray();
  }

  /**
   * Auxiliary data whose text metadatum breaks Conway's {@code .size(0..64)} leaf bound (TX-21).
   */
  private static byte[] oversizedMetadata(int seed) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(1)
        .writeText("x".repeat(65 + seed))
        .toByteArray();
  }

  private static byte[] standalone(byte[] rawBody, byte[] rawWits, byte[] rawAux) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true);
    if (rawAux == null) {
      w.writeNull();
    } else {
      w.writeEncoded(rawAux);
    }
    return w.toByteArray();
  }

  private static Transaction.Input input(int fill, int index) {
    return new Transaction.Input(filled(32, fill), index);
  }

  /** A 29-byte CIP-19 enterprise payment address on {@code networkId}. */
  private static byte[] address(int networkId) {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) (0x60 | (networkId & 0x0F));
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
