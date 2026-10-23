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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The pre-Conway protocol-parameter update mechanism (P2 of #47/#50) — the Shelley→Babbage PPUP
 * rule, by which the federated genesis keys change protocol parameters mid-era (the era hard forks
 * are handled separately in P3). The transaction body's {@code update} field (key 6) is
 *
 * <pre>
 *   update = [ proposed_protocol_parameter_updates, epoch ]
 *   proposed_protocol_parameter_updates = { genesis_keyhash =&gt; protocol_param_update }
 *   protocol_param_update = { uint =&gt; value }     ; param index =&gt; new value
 * </pre>
 *
 * <p>An update is <b>adopted</b> — iff at least {@code updateQuorum} genesis keys proposed the
 * <em>identical</em> {@code protocol_param_update} (the Shelley UPEC rule, upstream {@code
 * Upec.votedValue}) — at the boundary that <b>ends</b> the epoch named by the {@code epoch} field,
 * so the adopted value is in force from {@code epoch + 1}. See {@link Proposals#voteEpoch()} for
 * why that field is not the epoch the change takes effect in.
 *
 * <p>This class is the era-agnostic <em>mechanism</em>: decode the proposals, find the quorum
 * winner, and extract its scalar deltas via a supplied per-era index→cli-key map (P3 grounds the
 * actual per-era maps — the index sets differ Shelley vs Alonzo vs Babbage).
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link
 * GenesisStakingReplay} / {@link ChainDerivedCostModels}, driven only by {@code main()} drivers.
 * Its output is a parameter-update tally for those drivers — a <b>harness result, not consensus
 * evidence</b>: the node never consults it to accept, reject, forge or serve anything, and a
 * divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 *
 * <p><b>No authority is checked here.</b> {@link #decode} takes every key of the proposals as a
 * genesis key and {@link #quorumWinner} counts it: neither that the key is one of the genesis keys
 * ({@code Shelley/Rules/Ppup.hs:163-168} at cardano-ledger {@code a8202cd7f3}) nor that its
 * delegate signed the transaction ({@code Shelley/UTxO.hs:188-201}) is looked at, and the drivers
 * hand it bodies without their witness sets. A winner here says what a block's bytes proposed, not
 * that a genesis quorum proposed it; on blocks the chain accepted the two are the same. The ledger
 * rule is {@code PreConwayUpdateState.collect} over {@code GenesisDelegations} in {@code
 * ledger-conway} (defect T6).
 */
public final class PreConwayPParamUpdate {

  private static final HexFormat HEX = HexFormat.of();
  private static final int UPDATE_KEY = 6; // transaction_body key 6 = update

  /**
   * The {@code protocol_param_update} map key for {@code cost_models} (the {@code costmdls} field).
   * Confirmed against upstream {@code IntersectMBO/cardano-ledger} CDDL: the Alonzo + Babbage
   * {@code protocol_param_update} carry {@code ? 18 : cost_models} ("cost models for script
   * languages").
   */
  private static final int COST_MODELS_KEY = 18;

  // The protocol_param_update keys of the reward-formula parameters (see RewardParamDelta).
  private static final int N_OPT_KEY = 8;
  private static final int A0_KEY = 9;
  private static final int RHO_KEY = 10;
  private static final int TAU_KEY = 11;
  private static final int DECENTRALISATION_KEY = 12;

  /**
   * The {@code update} field: each genesis key's raw {@code protocol_param_update}, + the update's
   * {@code epoch} field.
   *
   * @param byGenesisKey genesis key hash (hex) → that key's verbatim {@code protocol_param_update}
   * @param voteEpoch the update's {@code epoch} field — the epoch the proposal <b>votes in</b>, not
   *     the epoch the change takes effect in. Upstream {@code Shelley.Rules.Ppup} requires {@code
   *     currentEpoch == te} for a proposal submitted before {@code firstSlotNextEpoch - 2 *
   *     stabilityWindow} (it joins {@code proposals}) and {@code currentEpoch + 1 == te} after it
   *     (it waits in {@code futureProposals} and is promoted by {@code Newpp.updatePpup} at the
   *     next boundary) — otherwise the transaction fails with {@code PPUpdateWrongEpoch}. Either
   *     way UPEC tallies the proposal at the boundary that <em>ends</em> epoch {@code voteEpoch},
   *     so an adopted update is in force from {@code voteEpoch + 1}.
   */
  public record Proposals(Map<String, byte[]> byGenesisKey, long voteEpoch) {
    public Proposals {
      byGenesisKey = Map.copyOf(byGenesisKey);
    }
  }

  private PreConwayPParamUpdate() {}

  /** Decode the {@code update} field (body key 6), or empty if the body has none. */
  public static Optional<Proposals> decode(byte[] txBodyBytes) {
    // WS75: the update [proposals, epoch] is a RecD record, so it may be framed header-first; read
    // the normalized body (TxPartGrammar), where it is a definite record.
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(txBodyBytes, TxPartGrammar.Part.BODY)));
    long n = r.readMapHeader();
    // LED16-2: the body map may be indefinite-length (n < 0) — iterate to the break instead.
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key != UPDATE_KEY) {
        r.skipValue();
        continue;
      }
      long updateArity = r.readArrayHeader(); // [ proposals, epoch ]
      boolean updateIndef = updateArity < 0;
      long proposers = r.readMapHeader();
      boolean proposersIndef = proposers < 0;
      Map<String, byte[]> byKey = new LinkedHashMap<>();
      for (long j = 0; proposersIndef ? !r.tryReadBreak() : j < proposers; j++) {
        byte[] genesisKey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
        byte[] ppupdate =
            r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // raw, for quorum grouping
        byKey.put(HEX.formatHex(genesisKey), ppupdate);
      }
      long voteEpoch = r.readUInt();
      if (updateIndef) {
        r.tryReadBreak();
      }
      return Optional.of(new Proposals(byKey, voteEpoch));
    }
    return Optional.empty();
  }

  /**
   * The {@code protocol_param_update} that ≥ {@code quorum} genesis keys proposed identically (the
   * UPEC winner), or empty if none reaches quorum. Grouped by the <em>canonical</em> update bytes:
   * two genesis keys proposing the same parameter map with different CBOR key orders (or integer
   * encodings) still vote for the same update. The returned bytes are the first-seen verbatim
   * encoding of the winning update.
   */
  public static Optional<byte[]> quorumWinner(Proposals proposals, long quorum) {
    Map<String, Long> votes = new LinkedHashMap<>();
    Map<String, byte[]> byHex = new LinkedHashMap<>();
    for (byte[] ppupdate : proposals.byGenesisKey().values()) {
      String hex = HEX.formatHex(canonicalizeCbor(ppupdate));
      votes.merge(hex, 1L, Long::sum);
      byHex.putIfAbsent(hex, ppupdate);
    }
    return votes.entrySet().stream()
        .filter(e -> e.getValue() >= quorum)
        .map(e -> byHex.get(e.getKey()))
        .findFirst();
  }

  /**
   * The canonical CBOR of {@code raw}: definite-length arrays, maps with entries sorted by
   * canonical key bytes (unsigned lexicographic), minimal integer encodings, definite-length byte
   * and text strings. Tags are preserved with canonically encoded content; floats, booleans, null
   * and other simple values are copied verbatim. Falls back to {@code raw} when malformed (or with
   * trailing bytes), so a corrupt proposal groups by its verbatim bytes instead of vanishing.
   */
  static byte[] canonicalizeCbor(byte[] raw) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(raw));
      CborWriter w = new CborWriter();
      writeCanonical(r, w);
      if (r.hasRemaining()) {
        return raw;
      }
      return w.toByteArray();
    } catch (RuntimeException e) {
      return raw;
    }
  }

  /** Encode one CBOR item from {@code r} into {@code w} in canonical form. */
  private static void writeCanonical(CborReader r, CborWriter w) {
    switch (r.peekMajorType()) {
      case 0 -> w.writeUInt(r.readUInt());
      case 1 -> w.writeInt(r.readInt());
      case 2 -> w.writeBytes(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      case 3 -> w.writeText(r.readTextString());
      case 4 -> {
        long n = r.readArrayHeader();
        if (n < 0) {
          List<byte[]> items = new ArrayList<>();
          while (!r.tryReadBreak()) {
            CborWriter iw = new CborWriter();
            writeCanonical(r, iw);
            items.add(iw.toByteArray());
          }
          w.writeArrayHeader(items.size());
          for (byte[] item : items) {
            w.writeEncoded(item);
          }
        } else {
          w.writeArrayHeader(n);
          for (long i = 0; i < n; i++) {
            writeCanonical(r, w);
          }
        }
      }
      case 5 -> {
        long n = r.readMapHeader();
        List<byte[][]> entries = new ArrayList<>();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            entries.add(readCanonicalEntry(r));
          }
        } else {
          for (long i = 0; i < n; i++) {
            entries.add(readCanonicalEntry(r));
          }
        }
        entries.sort((a, b) -> Arrays.compareUnsigned(a[0], b[0]));
        w.writeMapHeader(entries.size());
        for (byte[][] e : entries) {
          w.writeEncoded(e[0]);
          w.writeEncoded(e[1]);
        }
      }
      case 6 -> {
        long tag = r.readTag();
        CborWriter cw = new CborWriter();
        writeCanonical(r, cw);
        w.writeTag(tag);
        w.writeEncoded(cw.toByteArray());
      }
      default -> w.writeEncoded(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
  }

  /** Decode one map entry into its canonical key and value encodings. */
  private static byte[][] readCanonicalEntry(CborReader r) {
    CborWriter kw = new CborWriter();
    writeCanonical(r, kw);
    CborWriter vw = new CborWriter();
    writeCanonical(r, vw);
    return new byte[][] {kw.toByteArray(), vw.toByteArray()};
  }

  /**
   * The scalar deltas of a {@code protocol_param_update}, mapped from its param indices to the
   * cli-key names {@link PParamsState} uses, via the era's {@code indexToKey} map (P3). Only
   * uint-valued entries are extracted (the scalar params); rational/structured entries (a0, rho,
   * cost models) are skipped — they are not part of the cert's compared scalar surface.
   */
  public static Map<String, Long> scalarDelta(byte[] ppupdate, Map<Integer, String> indexToKey) {
    CborReader r = new CborReader(MemorySegment.ofArray(ppupdate));
    long n = r.readMapHeader();
    Map<String, Long> delta = new LinkedHashMap<>();
    // LED16-2: the ppupdate map may be indefinite-length (n < 0) — iterate to the break instead.
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      int index = (int) r.readUInt();
      String key = indexToKey.get(index);
      if (key != null && r.peekMajorType() == 0) { // major type 0 = unsigned int (a scalar)
        delta.put(key, r.readUInt());
      } else {
        r.skipValue();
      }
    }
    return delta;
  }

  /**
   * The reward-formula parameters a {@code protocol_param_update} sets, each absent unless the
   * update sets it (defect N28): the five values of {@link RewardParams}, which the reward update
   * reads from the protocol parameters and nowhere else.
   *
   * <p>Keys, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs}: {@code 8} {@code nOpt} ({@code
   * :426}), {@code 9} {@code a0} ({@code :435}), {@code 10} {@code rho} ({@code :444}), {@code 11}
   * {@code tau} ({@code :453}) and {@code 12} {@code d} ({@code :462}); the same keys at {@code
   * :414}, {@code :422}, {@code :430}, {@code :438} and {@code :446} in {@code
   * cardano-ledger-conway-1.22.1.0}. Alonzo keeps all five and Babbage drops {@code d}: from
   * Babbage on the getter is the constant zero ({@code Babbage/PParams.hs:199}; {@code :198}).
   *
   * @param nOpt update key 8
   * @param a0 update key 9
   * @param rho update key 10
   * @param tau update key 11
   * @param decentralisation update key 12, {@code d}
   */
  public record RewardParamDelta(
      OptionalLong nOpt,
      Optional<Ratio> a0,
      Optional<Ratio> rho,
      Optional<Ratio> tau,
      Optional<Ratio> decentralisation) {

    /** Whether the update sets none of the five. */
    public boolean isEmpty() {
      return nOpt.isEmpty()
          && a0.isEmpty()
          && rho.isEmpty()
          && tau.isEmpty()
          && decentralisation.isEmpty();
    }

    /** {@code base} with every reward-formula parameter this update sets replaced. */
    public RewardParams overlay(RewardParams base) {
      return new RewardParams(
          rho.orElse(base.rho()),
          tau.orElse(base.tau()),
          a0.orElse(base.a0()),
          nOpt.orElse(base.nOpt()),
          decentralisation.orElse(base.d()));
    }
  }

  /**
   * The {@link RewardParamDelta} of a {@code protocol_param_update}. The update is read by the
   * typed reader of the ledger half ({@link UpdateProposals#decodeParamsUpdate}), so a ratio is the
   * exact reduced {@link Ratio} the node holds, in either list form.
   *
   * @throws RuntimeException when the map is not a {@code protocol_param_update} of a pre-Conway
   *     era; the node refuses the transaction that carries such a map
   */
  public static RewardParamDelta rewardParamDelta(byte[] ppupdate) {
    UpdateProposals.ParamsUpdate update = UpdateProposals.decodeParamsUpdate(ppupdate);
    // The kind of a value follows from its key (UpdateProposals.classify): 8 is an unsigned
    // integer, 9 to 12 are ratios.
    OptionalLong nOpt =
        update
            .value(N_OPT_KEY)
            .map(value -> OptionalLong.of(((UpdateProposals.ParamValue.Uint) value).value()))
            .orElseGet(OptionalLong::empty);
    return new RewardParamDelta(
        nOpt,
        ratioOf(update, A0_KEY),
        ratioOf(update, RHO_KEY),
        ratioOf(update, TAU_KEY),
        ratioOf(update, DECENTRALISATION_KEY));
  }

  private static Optional<Ratio> ratioOf(UpdateProposals.ParamsUpdate update, int key) {
    return update.value(key).map(value -> ((UpdateProposals.ParamValue.Rational) value).ratio());
  }

  /**
   * The {@code cost_models} ({@code costmdls}) carried by a {@code protocol_param_update}, or empty
   * if it proposes no cost-model change (no key {@value #COST_MODELS_KEY}). This is the pre-Conway
   * (Shelley→Babbage) counterpart of the Conway governance {@code ParameterChange} cost-model fold:
   * the from-genesis phase-2 soak derives the per-epoch cost models <em>from the chain's own
   * on-chain PPUs</em> instead of a vendored koios table, so it is oracle-grade on any network.
   *
   * <p><b>Shape (upstream {@code IntersectMBO/cardano-ledger} CDDL).</b> The {@code cost_models}
   * value is a map {@code { language_id => [int64...] }}: Alonzo {@code {* language => cost_model}}
   * with {@code language = 0} (PlutusV1, {@code cost_model = [166*166 int64]}); Babbage {@code {? 0
   * : [166 int64], ? 1 : [175 int64]}} (V1 + V2). This is byte-identically the form {@link
   * CostModels#decode} reads (and {@link CostModels#encodeCbor} writes), so the extraction reuses
   * it — handling both definite- and indefinite-length maps/vectors.
   */
  public static Optional<CostModels> costModelsDelta(byte[] ppupdate) {
    CborReader r = new CborReader(MemorySegment.ofArray(ppupdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      int index = (int) r.readUInt();
      if (index == COST_MODELS_KEY) {
        return Optional.of(CostModels.decode(r));
      }
      r.skipValue();
    }
    return Optional.empty();
  }
}
