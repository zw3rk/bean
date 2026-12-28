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
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * B1 (shadow only): compares {@link GenesisParamState} on a from-genesis boot with what each
 * consumer uses, at boot and at each epoch boundary. It logs and counts. It reads from the
 * consumers and writes to none of them, and nothing it computes reaches a decision.
 *
 * <p>On a boot whose mempool follows the network's parameters ({@link FromGenesisParamFollower})
 * the follower owns the state and its fold, and this shadow only reads it ({@link #borrowing}); the
 * mempool is then compared with the ENACTED view, which is what it runs on.
 *
 * <p>Default on; {@code -Dcardano.bean.genesisparams.shadow=false} switches it off. Every entry
 * point swallows its own failure (counted), so the RATIFY monitor's lock and the follow thread
 * never see an exception from here.
 *
 * <p>Logging: one WARNING per (consumer, key, epoch). While the boot re-fold runs, a standing
 * disagreement (the same two values as at the previous epoch) is folded into one summary line per
 * consumer when the re-fold ends ({@link #endRefold}); a new fact is always logged.
 */
final class GenesisParamShadow {

  private static final System.Logger LOG = System.getLogger(GenesisParamShadow.class.getName());

  /** The off switch. */
  static final String PROPERTY = "cardano.bean.genesisparams.shadow";

  /** The protocol major B1 assumes (shelley-genesis); see {@link #create}. */
  static final long ASSUMED_MAJOR = FromGenesisParamFollower.ASSUMED_MAJOR;

  private static final int SEEN_CAP = 16_384;

  /** The consumers compared. */
  enum Who {
    RATIFY("ratify"),
    MEMPOOL("mempool"),
    N2C("n2c"),
    LEIOS("leios"),
    CAPS("ref_script_caps"),
    MAJOR("mempool_major");

    final String label;

    Who(String label) {
      this.label = label;
    }
  }

  /**
   * What the consumers hold, as suppliers so a later value is read when asked.
   *
   * @param ratifyHolder RATIFY's own parameter array
   * @param mempoolBase the parameters the from-genesis mempool was armed with, or {@code null}
   * @param mempoolMajor the mempool's protocol major
   * @param n2c the array N2C serves
   * @param mempoolNow the parameters the mempool runs on now, when a {@link
   *     FromGenesisParamFollower} feeds it ({@code null}: {@code mempoolBase} with the caps)
   * @param n2cLive the array N2C serves now, read live at each comparison when non-null
   *     ({@code null}: the static boot array {@code n2c})
   */
  record Sources(
      Supplier<byte[]> ratifyHolder,
      ProtocolParams mempoolBase,
      RefScriptCapSchedule caps,
      LeiosParamsSchedule leios,
      IntSupplier mempoolMajor,
      byte[] n2c,
      LeiosPrototype generation,
      long slotLengthMs,
      long sizeRb,
      Supplier<ProtocolParams> mempoolNow,
      Supplier<byte[]> n2cLive) {

    /** Without a following mempool (the frozen from-genesis posture). */
    Sources(
        Supplier<byte[]> ratifyHolder,
        ProtocolParams mempoolBase,
        RefScriptCapSchedule caps,
        LeiosParamsSchedule leios,
        IntSupplier mempoolMajor,
        byte[] n2c,
        LeiosPrototype generation,
        long slotLengthMs,
        long sizeRb) {
      this(
          ratifyHolder,
          mempoolBase,
          caps,
          leios,
          mempoolMajor,
          n2c,
          generation,
          slotLengthMs,
          sizeRb,
          null,
          null);
    }

    /** Without a following mempool, with a live N2C source. */
    Sources(
        Supplier<byte[]> ratifyHolder,
        ProtocolParams mempoolBase,
        RefScriptCapSchedule caps,
        LeiosParamsSchedule leios,
        IntSupplier mempoolMajor,
        byte[] n2c,
        LeiosPrototype generation,
        long slotLengthMs,
        long sizeRb,
        Supplier<byte[]> n2cLive) {
      this(
          ratifyHolder,
          mempoolBase,
          caps,
          leios,
          mempoolMajor,
          n2c,
          generation,
          slotLengthMs,
          sizeRb,
          null,
          n2cLive);
    }
  }

  /** One disagreement: the update key, B1's value and the consumer's. */
  record Diff(int key, String b1, String consumer) {
    boolean absent() {
      return "absent".equals(consumer);
    }
  }

  private final GenesisParamState state;
  private final String notBuilt;
  private final Sources src;

  /** Whether this shadow folds the state itself; false when a follower owns it. */
  private final boolean foldsState;

  /**
   * (epoch, consumer, key) of a disagreement already counted, with the value pair it had. A
   * re-crossing of the same epoch (a replay, another fork) is not counted again unless the pair
   * changed (B1-F 1).
   */
  private final java.util.LinkedHashMap<Long, String> seen = new java.util.LinkedHashMap<>();
  private final EnumMap<Who, Long> disagreements = new EnumMap<>(Who.class);
  private final EnumMap<Who, Integer> disagreeingNow = new EnumMap<>(Who.class);

  /** The consumers actually compared; a skipped one has a reason in {@link #skipped} instead. */
  private final Set<Who> compared = java.util.EnumSet.noneOf(Who.class);

  private final EnumMap<Who, String> skipped = new EnumMap<>(Who.class);
  private final int[] bootWrong = new int[Who.values().length];
  private final int[] bootAbsent = new int[Who.values().length];
  private final Map<String, String> lastValues = new HashMap<>();
  private final Map<String, long[]> folded = new HashMap<>();
  private boolean live;
  private long failures;
  private long nanos;
  private boolean failureLogged;

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  /** Drop the metric section of an earlier boot in this JVM. For tests. */
  static synchronized void resetForTesting() {
    if (registration != null) {
      registration.close();
      registration = null;
    }
  }

  GenesisParamShadow(GenesisParamState state, String notBuilt, Sources src) {
    this(state, notBuilt, src, true);
  }

  private GenesisParamShadow(
      GenesisParamState state, String notBuilt, Sources src, boolean foldsState) {
    this.state = state;
    this.notBuilt = notBuilt;
    this.src = src;
    this.foldsState = foldsState;
    for (Who w : Who.values()) {
      disagreements.put(w, 0L);
      disagreeingNow.put(w, 0);
    }
  }

  static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY));
  }

  /**
   * Build B1 for a from-genesis boot and compare it at genesis, or {@code null} when the shadow is
   * switched off. A boot B1 cannot be built for still returns a shadow (with the reason, and the
   * {@code built} gauge at 0), and logs one line.
   *
   * <p>The era path is an ASSUMPTION: bean reads neither the node config nor its {@code
   * Test*HardForkAtEpoch} keys. B1 takes a chain whose shelley genesis states protocol major 12 and
   * whose dijkstra genesis has the 24 keys of rc-2026w41 to be born in the Dijkstra era, every
   * earlier era crossed at slot 0 (iohk-nix {@code leios-config.nix} sets all of them to 0).
   */
  static GenesisParamShadow create(Path shelleyGenesisFile, ShelleyGenesis shelley, Sources src) {
    if (!enabled()) {
      return null;
    }
    FromGenesisParamFollower.Built built =
        FromGenesisParamFollower.build(shelleyGenesisFile, shelley);
    return start(new GenesisParamShadow(built.state(), built.why(), src, true));
  }

  /**
   * As {@link #create}, reading the state {@code built} that a {@link FromGenesisParamFollower}
   * folds (or the state nobody follows, when the follower was not armed): this shadow then never
   * writes it. {@code null} when the shadow is switched off.
   */
  static GenesisParamShadow borrowing(
      FromGenesisParamFollower.Built built, boolean followerFolds, Sources src) {
    if (!enabled()) {
      return null;
    }
    return start(new GenesisParamShadow(built.state(), built.why(), src, !followerFolds));
  }

  private static GenesisParamShadow start(GenesisParamShadow shadow) {
    GenesisParamState state = shadow.state;
    String why = shadow.notBuilt;
    shadow.register();
    if (state == null) {
      LOG.log(System.Logger.Level.INFO, "GENESIS-PARAMS not built: " + why);
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          "GENESIS-PARAMS assumes every hard fork happens at epoch 0 (shelley protocol major 12 and"
              + " a 24-key dijkstra genesis); bean does not read Test*HardForkAtEpoch. Shadow only:"
              + " it logs and counts (the from-genesis mempool runs on the same state when"
              + " PPARAMS-SOURCE says source=network).");
      shadow.compareBoot();
    }
    return shadow;
  }

  GenesisParamState state() {
    return state;
  }

  boolean built() {
    return state != null;
  }

  // ----------------------------------------------------------------------------------- feeds

  /** The RATIFY monitor's enacted updates for the ENTERING {@code epoch} (every boundary). */
  synchronized void onEnacted(long epoch, List<byte[]> updates) {
    if (state == null) {
      return;
    }
    long t0 = System.nanoTime();
    try {
      if (foldsState) {
        state.enact(epoch, updates);
      }
      compareBoundary(epoch);
    } catch (RuntimeException e) {
      failed("boundary " + epoch, e);
    } finally {
      nanos += System.nanoTime() - t0;
    }
  }

  /** The protocol version the monitor enacted, in force from {@code epoch}. */
  synchronized void onVersion(long epoch, Governance.ProtocolVersion version) {
    if (state == null) {
      return;
    }
    try {
      if (foldsState) {
        state.enactVersion(epoch, version.major(), version.minor());
      }
    } catch (RuntimeException e) {
      failed("version " + epoch, e);
    }
  }

  /** A rollback to a point in {@code epoch}. */
  synchronized void onRollback(long epoch) {
    if (state == null) {
      return;
    }
    try {
      if (foldsState) {
        state.discardAfter(epoch);
      }
    } catch (RuntimeException e) {
      failed("rollback " + epoch, e);
    }
  }

  /** The boot re-fold is over: from here every disagreement is logged as it happens. */
  synchronized void endRefold() {
    live = true;
    for (Map.Entry<String, long[]> e : folded.entrySet()) {
      long[] f = e.getValue();
      log(
          System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[genesis-params] re-fold: %s %s differed at %d further epoch(s) with the same two"
                  + " values (first %d, last %d)",
              e.getKey().split("\\|")[0],
              e.getKey().split("\\|")[1],
              f[0],
              f[1],
              f[2]));
    }
    folded.clear();
  }

  /** Every line an instance logs also goes to {@link #tap}, which a test installs. */
  private void log(System.Logger.Level level, String message) {
    LOG.log(level, message);
    java.util.function.Consumer<String> t = tap;
    if (t != null) {
      t.accept(message);
    }
  }

  private volatile java.util.function.Consumer<String> tap;

  /** Test seam: see the lines this instance logs from now on. */
  void tapForTesting(java.util.function.Consumer<String> sink) {
    this.tap = sink;
  }

  private void failed(String what, RuntimeException e) {
    failures++;
    if (!failureLogged) {
      failureLogged = true;
      log(
          System.Logger.Level.WARNING,
          "[genesis-params] shadow failed at " + what + " (counted, not repeated): " + e);
    }
  }

  // ----------------------------------------------------------------------------- comparisons

  private void compareBoot() {
    try {
      compareAll(0, 0, true);
    } catch (RuntimeException e) {
      failed("boot", e);
    }
  }

  private void compareBoundary(long epoch) {
    compareAll(epoch, Math.max(0, epoch - 1), false);
    if (live) {
      // B1-F 2: one INFO line per boundary for nodes whose metrics are not scraped. Not during the
      // boot re-fold, which crosses every boundary of the chain.
      StringBuilder counts = new StringBuilder();
      for (Who w : Who.values()) {
        if (compared.contains(w)) {
          counts.append(' ').append(w.label).append('=').append(disagreeingNow.getOrDefault(w, 0));
        }
      }
      log(
          System.Logger.Level.INFO,
          String.format(
              Locale.ROOT,
              "[genesis-params] boundary epoch=%d disagreeing now:%s",
              epoch,
              counts.length() == 0 ? " none compared" : counts));
    }
  }

  private void compareAll(long epoch, long ratifyEpoch, boolean boot) {
    byte[] holder = src.ratifyHolder() == null ? null : src.ratifyHolder().get();
    if (holder != null) {
      observe(Who.RATIFY, epoch, compareArrays(state.enactedArrayFor(ratifyEpoch), holder), boot);
    } else {
      skip(Who.RATIFY, src.ratifyHolder() == null ? "no RATIFY seed" : "RATIFY holder empty");
    }
    byte[] n2cNow = src.n2cLive() != null ? src.n2cLive().get() : src.n2c();
    if (n2cNow != null) {
      // AD16: at every boundary, not only at boot: the served array N2C holds is compared with what
      // B1 serves for THIS epoch, so the consumer's gauge follows B1 instead of freezing at the boot
      // value. At boot the epoch is 0, as before. With a live source the comparison is against the
      // array N2C serves now, so a correctly wired boot (servedArrayFor with ratify.enact ON)
      // disagrees on nothing; without one the static boot array is compared, as before.
      observe(Who.N2C, epoch, compareArrays(state.servedArrayFor(epoch), n2cNow), boot);
    } else {
      skip(Who.N2C, "no served array");
    }
    ProtocolParams b1 = SnapshotLoader.protocolParamsFromArray(state.servedArrayFor(epoch));
    if (src.mempoolNow() != null && src.mempoolNow().get() != null) {
      // A following mempool runs on the enacted view (every enacted key): compare with that.
      ProtocolParams enacted = SnapshotLoader.protocolParamsFromArray(state.enactedArrayFor(epoch));
      observe(Who.MEMPOOL, epoch, compareMempool(enacted, src.mempoolNow().get()), boot);
    } else if (src.mempoolBase() != null) {
      ProtocolParams mp =
          src.caps() != null ? src.caps().applyTo(src.mempoolBase(), epoch) : src.mempoolBase();
      observe(Who.MEMPOOL, epoch, compareMempool(b1, mp), boot);
    } else {
      skip(Who.MEMPOOL, "from-genesis mempool not armed");
    }
    if (src.caps() != null) {
      observe(
          Who.CAPS,
          epoch,
          compareCaps(b1, src.caps().applyTo(new ProtocolParams(0, 0), epoch)),
          boot);
    } else {
      skip(Who.CAPS, "no reference-script cap schedule");
    }
    if (src.leios() != null) {
      observe(Who.LEIOS, epoch, compareLeios(epoch), boot);
    } else {
      skip(Who.LEIOS, "no Leios schedule");
    }
    if (src.mempoolMajor() != null) {
      long mine = majorOf(state.servedArrayFor(epoch));
      long theirs = src.mempoolMajor().getAsInt();
      observe(
          Who.MAJOR,
          epoch,
          mine == theirs
              ? List.of()
              : List.of(new Diff(14, Long.toString(mine), Long.toString(theirs))),
          boot);
    } else {
      skip(Who.MAJOR, "no mempool");
    }
  }

  /** A consumer that was not compared must not read as one that agrees. */
  private void skip(Who who, String reason) {
    if (!compared.contains(who)) {
      skipped.put(who, reason);
    }
  }

  private static long majorOf(byte[] array) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(
                GenesisPParams.slots(array).get(GenesisPParams.PROTOCOL_VERSION_INDEX)));
    r.readArrayHeader();
    return r.readUInt();
  }

  /** Entry by entry, rationals by value; an entry the consumer's array lacks is "absent". */
  static List<Diff> compareArrays(byte[] b1Array, byte[] consumerArray) {
    List<byte[]> mine = GenesisPParams.slots(b1Array);
    List<byte[]> theirs = GenesisPParams.slots(consumerArray);
    List<Diff> out = new ArrayList<>();
    for (int i = 0; i < mine.size(); i++) {
      int key =
          i == GenesisPParams.PROTOCOL_VERSION_INDEX ? 14 : GenesisPParams.updateKeyOfIndex(i);
      if (i >= theirs.size()) {
        out.add(new Diff(key, ParamCbor.show(mine.get(i)), "absent"));
      } else if (!ParamCbor.sameValue(mine.get(i), theirs.get(i))) {
        out.add(new Diff(key, ParamCbor.show(mine.get(i)), ParamCbor.show(theirs.get(i))));
      }
    }
    return out;
  }

  private static void field(List<Diff> out, int key, Object b1, Object consumer) {
    if (!Objects.equals(b1, consumer)) {
      out.add(new Diff(key, String.valueOf(b1), String.valueOf(consumer)));
    }
  }

  static List<Diff> compareMempool(ProtocolParams b, ProtocolParams m) {
    List<Diff> d = new ArrayList<>();
    field(d, 0, b.minFeeA(), m.minFeeA());
    field(d, 1, b.minFeeB(), m.minFeeB());
    field(d, 2, b.maxBlockBodySize(), m.maxBlockBodySize());
    field(d, 3, b.maxTxSize(), m.maxTxSize());
    field(d, 4, b.maxBlockHeaderSize(), m.maxBlockHeaderSize());
    field(d, 5, b.keyDeposit(), m.keyDeposit());
    field(d, 6, b.poolDeposit(), m.poolDeposit());
    field(d, 7, b.eMax(), m.eMax());
    field(d, 16, b.minPoolCost(), m.minPoolCost());
    field(d, 17, b.coinsPerUtxoByte(), m.coinsPerUtxoByte());
    field(d, 18, models(b), models(m));
    field(d, 19, b.priceMem() + " " + b.priceSteps(), m.priceMem() + " " + m.priceSteps());
    field(
        d,
        20,
        b.maxTxExUnitsMem() + "/" + b.maxTxExUnitsSteps(),
        m.maxTxExUnitsMem() + "/" + m.maxTxExUnitsSteps());
    field(
        d,
        21,
        b.maxBlockExUnitsMem() + "/" + b.maxBlockExUnitsSteps(),
        m.maxBlockExUnitsMem() + "/" + m.maxBlockExUnitsSteps());
    field(d, 22, b.maxValSize(), m.maxValSize());
    field(d, 23, b.collateralPercentage(), m.collateralPercentage());
    field(d, 24, b.maxCollateralInputs(), m.maxCollateralInputs());
    field(d, 30, b.govActionDeposit(), m.govActionDeposit());
    field(d, 31, b.drepDeposit(), m.drepDeposit());
    field(d, 33, b.minFeeRefScriptCostPerByte(), m.minFeeRefScriptCostPerByte());
    field(d, 34, b.maxRefScriptSizePerBlock(), m.maxRefScriptSizePerBlock());
    field(d, 35, b.maxRefScriptSizePerTx(), m.maxRefScriptSizePerTx());
    field(d, 36, b.refScriptCostStride(), m.refScriptCostStride());
    field(d, 37, b.refScriptCostMultiplier(), m.refScriptCostMultiplier());
    return d;
  }

  private static String models(ProtocolParams p) {
    StringBuilder s = new StringBuilder();
    new java.util.TreeMap<>(p.costModels().byLanguage())
        .forEach(
            (l, v) ->
                s.append('V')
                    .append(l + 1)
                    .append('=')
                    .append(v.length)
                    .append('#')
                    .append(Integer.toHexString(java.util.Arrays.hashCode(v)))
                    .append(' '));
    return s.length() == 0 ? "none" : s.toString().trim();
  }

  static List<Diff> compareCaps(ProtocolParams b, ProtocolParams c) {
    List<Diff> d = new ArrayList<>();
    field(d, 34, b.maxRefScriptSizePerBlock(), c.maxRefScriptSizePerBlock());
    field(d, 35, b.maxRefScriptSizePerTx(), c.maxRefScriptSizePerTx());
    return d;
  }

  private List<Diff> compareLeios(long epoch) {
    List<byte[]> e = GenesisPParams.slots(state.servedArrayFor(epoch));
    Ratio q = ParamCbor.ratio(e.get(41));
    // B1 keeps the network's raw values, so this conversion must not apply the W42 wire-ceiling
    // guard (the generation overload throws on a key 45 above 600,000). A refused enactment is
    // kept out of the schedule on purpose (Q4, 2026-10-26); the disagreement it makes with B1 is
    // the intended report, not a comparison failure.
    LeiosParams mine =
        LeiosParams.fromDijkstraGenesis(
            ParamCbor.uint(e.get(37)),
            ParamCbor.uint(e.get(38)),
            ParamCbor.uint(e.get(39)),
            ParamCbor.uint(e.get(40)),
            q.numerator().longValueExact(),
            q.denominator().longValueExact(),
            ParamCbor.uint(e.get(42)),
            ParamCbor.uint(e.get(43)),
            src.sizeRb(),
            src.slotLengthMs());
    List<Diff> d = new ArrayList<>();
    field(d, 40, mine, src.leios().paramsFor(epoch));
    CborReader r = new CborReader(MemorySegment.ofArray(e.get(44)));
    r.readArrayHeader();
    long mem = r.readUInt();
    long steps = r.readUInt();
    field(
        d,
        47,
        (mem <= 0 ? Long.MAX_VALUE : mem) + "/" + (steps <= 0 ? Long.MAX_VALUE : steps),
        src.leios().maxEbExUnitsMemFor(epoch) + "/" + src.leios().maxEbExUnitsStepsFor(epoch));
    field(d, 48, ParamCbor.uint(e.get(45)), src.leios().maxRefScriptSizePerEbFor(epoch));
    return d;
  }

  // ------------------------------------------------------------------------------- reporting

  private void observe(Who who, long epoch, List<Diff> diffs, boolean boot) {
    compared.add(who);
    skipped.remove(who);
    disagreeingNow.put(who, diffs.size());
    if (boot) {
      for (Diff d : diffs) {
        if (d.absent()) {
          bootAbsent[who.ordinal()]++;
        } else {
          bootWrong[who.ordinal()]++;
        }
      }
    }
    java.util.Set<String> now = new java.util.HashSet<>();
    for (Diff d : diffs) {
      String standing =
          who.label + "|key " + d.key() + " (" + GenesisParamState.nameOfKey(d.key()) + ")";
      now.add(standing);
      long id = (epoch << 16) | ((long) who.ordinal() << 8) | d.key();
      String pair = d.b1() + "|" + d.consumer();
      String prior = seen.put(id, pair);
      if (pair.equals(prior)) {
        continue; // the same fact at the same (epoch, consumer, key): a re-crossing
      }
      if (seen.size() > SEEN_CAP) {
        var it = seen.keySet().iterator();
        it.next();
        it.remove();
      }
      disagreements.merge(who, 1L, Long::sum);
      if (pair.equals(lastValues.get(standing))) {
        // The same two values as at the previous comparison: not a new fact. During the re-fold
        // it is counted for the one summary line; afterwards it is only counted in the metric.
        if (!live) {
          long[] f = folded.computeIfAbsent(standing, k -> new long[] {0, epoch, epoch});
          f[0]++;
          f[2] = epoch;
        }
        continue;
      }
      lastValues.put(standing, pair);
      log(
          System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[genesis-params] DISAGREE consumer=%s key=%d (%s) epoch=%d: b1=%s consumer=%s",
              who.label,
              d.key(),
              GenesisParamState.nameOfKey(d.key()),
              epoch,
              d.b1(),
              d.consumer()));
    }
    // A difference that was there and is gone: logged once.
    var it = lastValues.keySet().iterator();
    while (it.hasNext()) {
      String standing = it.next();
      if (standing.startsWith(who.label + "|") && !now.contains(standing)) {
        it.remove();
        log(
            System.Logger.Level.WARNING,
            String.format(
                Locale.ROOT,
                "[genesis-params] consumer=%s %s epoch=%d: now agrees with B1",
                who.label,
                standing.substring(standing.indexOf('|') + 1),
                epoch));
      }
    }
  }

  /** The boot table line, once the boot has the schedule decision. */
  synchronized void report(ParamScheduleAuthority.Decision decision) {
    if (state == null) {
      return;
    }
    StringBuilder t = new StringBuilder();
    for (Who w : Who.values()) {
      if (t.length() > 0) {
        t.append(' ');
      }
      if (!compared.contains(w)) {
        t.append(w.label)
            .append("=skipped(")
            .append(skipped.getOrDefault(w, "not compared"))
            .append(')');
        continue;
      }
      t.append(w.label).append('=').append(bootWrong[w.ordinal()]);
      if (bootAbsent[w.ordinal()] > 0) {
        t.append('+').append(bootAbsent[w.ordinal()]).append("absent");
      }
    }
    log(
        System.Logger.Level.INFO,
        String.format(
            Locale.ROOT,
            "GENESIS-PARAMS: built=1 width=%d authoritative=%s source=%s disagreements at genesis"
                + " %s; stale keys now: %s",
            GenesisPParams.WIDTH,
            decision.authoritative(),
            decision.source().label(),
            t,
            state.staleSince(Long.MAX_VALUE)));
  }

  private void register() {
    synchronized (GenesisParamShadow.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("genesis-params", this::prometheus);
    }
  }

  synchronized String prometheus() {
    StringBuilder out = new StringBuilder();
    out.append(
            "# HELP bean_genesis_params_built 1 when the shadow built the from-genesis parameter")
        .append(" state (B1), 0 when it could not.\n")
        .append("# TYPE bean_genesis_params_built gauge\n")
        .append("bean_genesis_params_built ")
        .append(state == null ? 0 : 1)
        .append('\n');
    if (state == null) {
      return out.toString();
    }
    out.append("# HELP bean_genesis_params_width entries in the built parameter array.\n")
        .append("# TYPE bean_genesis_params_width gauge\n")
        .append("bean_genesis_params_width ")
        .append(GenesisPParams.WIDTH)
        .append('\n');
    out.append("# HELP bean_genesis_params_disagreements_total Distinct (consumer, key, epoch)")
        .append(" triples at which a consumer's value differed from B1, this process. The boot")
        .append(" re-fold counts the historical epochs; resets at restart.\n")
        .append("# TYPE bean_genesis_params_disagreements_total counter\n");
    disagreements.forEach(
        (w, n) ->
            out.append("bean_genesis_params_disagreements_total{consumer=\"")
                .append(w.label)
                .append("\"} ")
                .append(n)
                .append('\n'));
    out.append(
            "# HELP bean_genesis_params_compared 1 when the consumer was compared with B1, 0 when")
        .append(" it was skipped (no source: a skipped consumer has no disagreeing_keys sample")
        .append(" and says nothing about agreement).\n")
        .append("# TYPE bean_genesis_params_compared gauge\n");
    for (Who w : Who.values()) {
      out.append("bean_genesis_params_compared{consumer=\"")
          .append(w.label)
          .append("\"} ")
          .append(compared.contains(w) ? 1 : 0)
          .append('\n');
    }
    out.append("# HELP bean_genesis_params_disagreeing_keys Keys at which a compared consumer")
        .append(" differs from B1 at the newest comparison (none for a skipped consumer).\n")
        .append("# TYPE bean_genesis_params_disagreeing_keys gauge\n");
    for (Who w : Who.values()) {
      if (compared.contains(w)) {
        out.append("bean_genesis_params_disagreeing_keys{consumer=\"")
            .append(w.label)
            .append("\"} ")
            .append(disagreeingNow.get(w))
            .append('\n');
      }
    }
    out.append("# HELP bean_genesis_params_stale_keys_total Distinct (epoch, key) pairs where an")
        .append(
            " enacted ParameterChange touched a deferred key, so B1 serves the genesis value.\n")
        .append("# TYPE bean_genesis_params_stale_keys_total counter\n")
        .append("bean_genesis_params_stale_keys_total ")
        .append(state.staleDistinctTotal())
        .append('\n');
    out.append("# HELP bean_genesis_params_stale_keys Distinct keys that are stale at the newest")
        .append(" epoch.\n")
        .append("# TYPE bean_genesis_params_stale_keys gauge\n")
        .append("bean_genesis_params_stale_keys ")
        .append(state.staleSince(Long.MAX_VALUE).size())
        .append('\n');
    out.append("# HELP bean_genesis_params_fold_failed_total Enacted updates or comparisons the")
        .append(" shadow could not process (it carried on).\n")
        .append("# TYPE bean_genesis_params_fold_failed_total counter\n")
        .append("bean_genesis_params_fold_failed_total ")
        .append(failures + state.foldFailureTotal())
        .append('\n');
    out.append("# HELP bean_genesis_params_shadow_nanos_total Time spent folding and comparing.\n")
        .append("# TYPE bean_genesis_params_shadow_nanos_total counter\n")
        .append("bean_genesis_params_shadow_nanos_total ")
        .append(nanos)
        .append('\n');
    return out.toString();
  }

  /** The array N2C serves today (the built-in deployed-Conway set). */
  static byte[] servedByN2cToday() {
    return ConwayProtocolParams.pparams();
  }
}
