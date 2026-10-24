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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.HeaderFacts;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ScriptWellFormedness;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Decodes one ImmutableDB chunk item {@code [eraIdx, eraBlock]} exactly as the node's own paths
 * decode it, with the transaction-level <b>containment turned off for counting</b>: a transaction
 * the block decoder keeps as undecoded ({@link ConwayBlockBody.BlockTransaction#decoded()} false)
 * and a block the decoder refuses are both reported as {@link Finding}s, never skipped. It changes
 * no decoder; it only reads what the decoders already retain.
 *
 * <ul>
 *   <li><b>Byron</b> (era 0 EBB / 1 main): {@link ByronBlock#decode} for the header and {@link
 *       ByronTx#decodeBlockTxs} for the transactions.
 *   <li><b>Conway and Dijkstra</b> (7, 8): the follow path's own pair, {@link BlockView#decode}
 *       (envelope, header, transaction-part grammar at the era's decoder version) then {@link
 *       ConwayShapedBody#of} (typed transaction decode), with the strict-wire posture the follow
 *       path reads from {@link StrictWireValidation#enforcementConfigured()}.
 *   <li><b>Shelley to Babbage</b> (2..6): {@link BlockView} does not parse these, so the
 *       follow-path decoder set is run: the same envelope split by {@link SegwitBlock#decode} (the
 *       node's own, segment index clamped as the node does), then {@link
 *       ConwayBlockBody#decode(List, boolean, int)} with {@code preConway = true}. This is STRICTER
 *       than the from-genesis fold ({@code MultiEraReplay.decodeOne}): it also runs the strict
 *       block-vector check and the auxiliary data grammar, so a pre-Conway finding may be one the
 *       fold would not raise (never a false clean).
 *   <li><b>Every Praos-family era</b> (2..8): after the body, {@link HeaderFacts#decodeBlockArm}
 *       runs the consensus-side header decoder ({@code TPraosHeader} for arms 2..5, {@code
 *       PraosHeader} for 6..8) that the follow path, the sinks and the replays run. {@code
 *       HeaderValidator.verify} (VRF, KES; needs ledger state) and {@code
 *       HeaderValidator.readHeaderFields} (package-private) are NOT covered.
 *   <li><b>The fold's typed re-readers</b>, on every transaction that decoded and is valid (as
 *       {@code LedgerStateTracker} folds only those): {@link StakeDelegationCerts#fromTxBody} for
 *       arms 2..8 and {@link DelegationCerts#fromTxBody} for arms 7..8. A throw is a finding on
 *       that transaction (on the node: a σ fold failure that vetoes leadership). A Dijkstra
 *       sub_transactions hierarchy is refused by the block decoder and so is already a finding; its
 *       levels are NOT read one by one.
 *   <li><b>Body hash</b> (arms 7..8): {@link BlockView#bodyHashMatches} against the header, as the
 *       fetch verifier. For arms 2..6 the same check runs through {@link
 *       SegwitBlock#computedBodyHash} against {@link HeaderFacts#blockBodyHash}.
 *   <li><b>Not covered</b>: the scan is a decode gate, not a fold replay. It does not run the other
 *       typed body re-readers the node runs: {@code UpdateProposals.fromTxBody} (pre-Conway),
 *       {@code LedgerTransactionProjection.fromBody} and {@code
 *       LedgerStateEventProjection.fromBody} (LedgerAccountingProvider), and {@code
 *       Governance.fromTxBodyWithRaw} (GovernanceTracker).
 *   <li><b>An arm above 8</b> is a block finding ("unparsed era"), as the node refuses it.
 * </ul>
 */
public final class HistoryBlockDecode {

  private HistoryBlockDecode() {}

  /**
   * NDC-2 count-first evidence, OFF by default: also judge every Babbage-or-later transaction (both
   * {@code is_valid} arms) with {@link ScriptWellFormedness#describeMalformed} at the protocol
   * major ENACTED in the ledger at the block's slot, and report a malformed script as a finding.
   * Every such transaction on a chain passed upstream's {@code validateScriptsWellFormed}, so the
   * count over settled history must be exactly zero before {@code MonitoredRule.SCRIPT_WELL_FORMED}
   * may be enforced on the block path; a hit is a bean-only bound.
   *
   * <p>NDC-A17: the block header's major is NOT the enacted one (a producer stamps the next major
   * for the whole signalling window), so the enacted major comes from an {@link EnactedMajors}
   * table ({@value EnactedMajors#PROPERTY}). Without one, the scan judges at both the header's
   * major {@code h} and {@code h - 1} (the enacted major is one of them, see {@link EnactedMajors})
   * and reports a hit only when both refuse; a verdict that differs between the two is reported as
   * <em>undetermined</em>, which a clean count cannot hide. Costs one flat decode per distinct
   * Plutus script (two without a table), so it is a separate opt-in run, not part of the decoder
   * gate.
   */
  public static final String SCRIPT_WELL_FORMED_PROP = "cardano.bean.scan.scriptWellFormed";

  /**
   * The block arm of Babbage, where UTXOW's script well-formedness starts (the telescope index of
   * Babbage).
   */
  private static final int BABBAGE_ARM = 6;

  /**
   * One refusal: a transaction left undecoded ({@code txIndex >= 0}) or a block that could not be
   * decoded at all ({@code txIndex == BLOCK}).
   */
  public record Finding(int txIndex, Throwable cause) {
    /** The {@code txIndex} of a finding on the block itself. */
    public static final int BLOCK = -1;
  }

  /**
   * The result of decoding one block. {@code identityKnown} is false when not even the header could
   * be read; {@code slot}, {@code hash} and {@code prevHash} are then placeholders.
   */
  public record Outcome(
      int eraTag,
      boolean identityKnown,
      long slot,
      byte[] hash,
      byte[] prevHash,
      int txCount,
      List<Finding> findings) {}

  private static final byte[] NO_HASH = new byte[0];

  private static final String[] ERA_NAMES = {
    "byron", "byron", "shelley", "allegra", "mary", "alonzo", "babbage", "conway", "dijkstra"
  };

  /** The era's name for an {@code eraIdx}; {@code era-N} past the known arms. */
  public static String eraName(int eraTag) {
    return eraTag >= 0 && eraTag < ERA_NAMES.length ? ERA_NAMES[eraTag] : "era-" + eraTag;
  }

  /**
   * The decoder version a block of this era is decoded at (one place, so a rule change follows).
   */
  static int decoderVersion(int eraTag) {
    return TxPartGrammar.decoderVersionOfBlockArm(eraTag);
  }

  /**
   * Decode {@code rawItem}, a verbatim chunk item. Never throws for a malformed block. The enacted
   * majors the well-formedness scan needs come from the {@value EnactedMajors#PROPERTY} property
   * (read per call, and only when the scan is on): a caller that decodes many blocks passes its
   * own, see {@link #decode(byte[], ImmutableChunkInfo, EnactedMajors)}.
   */
  public static Outcome decode(byte[] rawItem, ImmutableChunkInfo info) {
    return decode(
        rawItem,
        info,
        Boolean.getBoolean(SCRIPT_WELL_FORMED_PROP)
            ? EnactedMajors.fromProperty()
            : EnactedMajors.unknown());
  }

  /** {@link #decode(byte[], ImmutableChunkInfo)} with the scan's source of enacted majors. */
  public static Outcome decode(byte[] rawItem, ImmutableChunkInfo info, EnactedMajors enacted) {
    int eraTag;
    try {
      CborReader peek = new CborReader(MemorySegment.ofArray(rawItem));
      peek.readArrayHeader();
      // NOD30-3: saturate out-of-int 64-bit era tags at Integer.MAX_VALUE instead of narrowing:
      // a bare (int) cast aliases 2^32 + k to k and wraps tags >= 2^31 negative.
      long rawTag = peek.readUInt();
      eraTag =
          Long.compareUnsigned(rawTag, Integer.MAX_VALUE) > 0 ? Integer.MAX_VALUE : (int) rawTag;
    } catch (RuntimeException | StackOverflowError e) {
      return new Outcome(-1, false, -1, NO_HASH, NO_HASH, 0, List.of(blockFinding(e)));
    }
    if (eraTag > BlockView.DIJKSTRA_BLOCK) {
      // The node refuses an era it does not parse (NodeFollower: "unparsed-era block").
      return new Outcome(
          eraTag,
          false,
          -1,
          NO_HASH,
          NO_HASH,
          0,
          List.of(blockFinding(new IllegalArgumentException("unparsed era: block arm " + eraTag))));
    }
    return eraTag < 2 ? decodeByron(rawItem, eraTag, info) : decodeSegwit(rawItem, eraTag, enacted);
  }

  private static Outcome decodeByron(byte[] raw, int tag, ImmutableChunkInfo info) {
    ByronBlock header;
    try {
      header = ByronBlock.decode(raw);
    } catch (RuntimeException | StackOverflowError e) {
      return new Outcome(tag, false, -1, NO_HASH, NO_HASH, 0, List.of(blockFinding(e)));
    }
    long slot = header.absoluteSlot(info.numRegularBlocks());
    try {
      int txs = ByronTx.decodeBlockTxs(raw).size();
      return new Outcome(tag, true, slot, header.hash(), header.prevHash(), txs, List.of());
    } catch (RuntimeException | StackOverflowError e) {
      return new Outcome(
          tag, true, slot, header.hash(), header.prevHash(), 0, List.of(blockFinding(e)));
    }
  }

  private static Outcome decodeSegwit(byte[] raw, int tag, EnactedMajors enacted) {
    byte[] headerCbor = null;
    EraHeaderPoint point = null;
    ConwayBlockBody body;
    byte[] preConwayBodyHash = null;
    int headerMajor = -1;
    try {
      if (tag == BlockView.CONWAY_BLOCK || tag == BlockView.DIJKSTRA_BLOCK) {
        BlockView view = BlockView.decode(raw);
        headerCbor = view.headerCbor();
        point = EraHeaderPoint.fromSegwitHeader(tag, headerCbor);
        body = ConwayShapedBody.of(view, StrictWireValidation.enforcementConfigured());
        // The fetch verifier's and the follow path's check: the body must hash to the header.
        // The hash depends on where the grammar ends each segment, so a decoder change that moves
        // a segment end shows up here even when the typed decode still succeeds.
        if (!view.bodyHashMatches(view.header().bodyHash())) {
          throw new IllegalStateException("body hash does not match the header's body hash");
        }
      } else {
        // The node's own envelope split (the same call the sinks and replays make).
        SegwitBlock split = SegwitBlock.decode(raw);
        headerCbor = split.header();
        point = EraHeaderPoint.fromSegwitHeader(tag, headerCbor);
        body = ConwayBlockBody.decode(split.segments(), true, decoderVersion(tag));
        preConwayBodyHash = split.computedBodyHash();
      }
      // The consensus-side header decode the follow path runs on every header (TPraosHeader for
      // arms 2..5, PraosHeader for 6..8). HeaderValidator.verify (VRF, KES) needs ledger state
      // and is NOT run here.
      HeaderFacts facts = HeaderFacts.decodeBlockArm(tag, headerCbor);
      headerMajor = facts.protocolMajor();
      if (preConwayBodyHash != null
          && !java.util.Arrays.equals(preConwayBodyHash, facts.blockBodyHash())) {
        throw new IllegalStateException("body hash does not match the header's body hash");
      }
    } catch (RuntimeException | StackOverflowError e) {
      return failed(raw, tag, headerCbor, point, e);
    }
    List<Finding> findings = new ArrayList<>();
    List<ConwayBlockBody.BlockTransaction> txs = body.transactions();
    boolean scanWellFormed = Boolean.getBoolean(SCRIPT_WELL_FORMED_PROP) && tag >= BABBAGE_ARM;
    LeiosPrototype scanGeneration = null;
    if (scanWellFormed) {
      try {
        scanGeneration = scanGeneration(tag);
      } catch (IllegalStateException | IllegalArgumentException noGeneration) {
        // Not a verdict: the judge cannot run at a generation it does not know, which a clean
        // count must not hide. One finding on the block; its transactions are not judged.
        findings.add(blockFinding(noGeneration));
        scanWellFormed = false;
      }
    }
    for (int i = 0; i < txs.size(); i++) {
      ConwayBlockBody.BlockTransaction t = txs.get(i);
      if (!t.decoded()) {
        findings.add(new Finding(i, t.decodeFailure()));
      } else {
        if (t.valid()) {
          Throwable refused = foldReaders(tag, t.bodyBytes());
          if (refused != null) {
            findings.add(new Finding(i, refused));
          }
        }
        if (scanWellFormed) {
          Throwable malformed =
              wellFormedness(t, tag, headerMajor, point.slot(), enacted, scanGeneration);
          if (malformed != null) {
            findings.add(new Finding(i, malformed));
          }
        }
      }
    }
    return new Outcome(
        tag, true, point.slot(), point.headerHash(), point.prevHash(), txs.size(), findings);
  }

  /**
   * The typed re-readers of the transaction body that the fold runs on every valid decoded
   * transaction: {@link StakeDelegationCerts#fromTxBody} (stake certificates; consensus {@code
   * LedgerStateTracker.applyTxBody}, from-genesis {@code MultiEraStakingReplay}) for arms 2..8 and
   * {@link DelegationCerts#fromTxBody} (vote delegation; {@code GovernanceTracker}) for arms 7..8.
   * A throw there is a σ fold failure on the node, which vetoes leadership. {@code
   * Governance.fromTxBody} already ran inside {@code ConwayTx.decodeBody}. Returns the refusal or
   * null.
   */
  private static Throwable foldReaders(int tag, byte[] bodyBytes) {
    try {
      StakeDelegationCerts.fromTxBody(bodyBytes);
      if (tag >= BlockView.CONWAY_BLOCK) {
        DelegationCerts.fromTxBody(bodyBytes);
      }
      return null;
    } catch (RuntimeException | StackOverflowError e) {
      return e;
    }
  }

  /**
   * The Leios prototype generation the well-formedness scan judges a block of arm {@code tag}
   * under: it selects the plutus release ({@code Phase2Validator.plutusRules}), whose protocol
   * version mapping and tables differ between the W35/W36 (plutus 1.68) and the W41 (plutus 1.71)
   * node. A Babbage or Conway block (arms 6..7, mainnet / preprod / preview) is judged at {@link
   * LeiosPrototype#active()}: {@link LeiosPrototype#NONE} unless overridden, exactly what those
   * nodes arm. A Dijkstra block (arm 8) exists only on magic-164, whose node arms the generation
   * from its genesis; a decode-only scan has no genesis, so it refuses to judge under the process
   * default and requires {@code -D}{@value LeiosPrototype#PROPERTY}{@code =<w35|w36|w41>} to name
   * the generation that node runs. A missing property is an {@link IllegalStateException}; an
   * unknown value is the {@link IllegalArgumentException} of {@link
   * LeiosPrototype#resolveOverride}.
   */
  static LeiosPrototype scanGeneration(int tag) {
    if (tag >= BlockView.DIJKSTRA_BLOCK) {
      String named = System.getProperty(LeiosPrototype.PROPERTY);
      if (LeiosPrototype.resolveOverride(named).isEmpty()) {
        throw new IllegalStateException(
            "script well-formedness scan (NDC-2): a Dijkstra block is judged under the plutus"
                + " release of the magic-164 node's generation, which this scan cannot read from"
                + " a genesis; set -D"
                + LeiosPrototype.PROPERTY
                + "=<w35|w36|w41> to the generation that node arms");
      }
    }
    return LeiosPrototype.active();
  }

  /**
   * The lowest protocol major a block of arm {@code tag} can be enacted at: the arm only exists
   * once its era's hard fork has been enacted (Babbage 7, Conway 9, Dijkstra 12). It keeps the
   * {@code h - 1} candidate of {@link #wellFormedness} inside the arm's own era.
   */
  static int eraFloorMajor(int tag) {
    if (tag >= BlockView.DIJKSTRA_BLOCK) {
      return 12;
    }
    return tag >= BlockView.CONWAY_BLOCK ? 9 : 7;
  }

  /**
   * NDC-2 / NDC-A17: {@link ScriptWellFormedness} over one decoded transaction (the property {@link
   * #SCRIPT_WELL_FORMED_PROP}) under {@code generation} ({@link #scanGeneration}), judged at the
   * ENACTED major:
   *
   * <ul>
   *   <li>when {@code enacted} knows the slot, at that major alone;
   *   <li>otherwise the enacted major is the header's {@code headerMajor} or one less (never below
   *       the arm's {@link #eraFloorMajor floor}): refused at both is a hit, accepted at both is
   *       clean, and a split is an <em>undetermined</em> finding (the scan cannot tell which major
   *       is enacted, and must not call it clean or a hit).
   * </ul>
   *
   * Returns the finding, or null when every script is well-formed.
   */
  private static Throwable wellFormedness(
      ConwayBlockBody.BlockTransaction t,
      int tag,
      int headerMajor,
      long slot,
      EnactedMajors enacted,
      LeiosPrototype generation) {
    try {
      java.util.OptionalInt known = enacted.at(slot);
      if (known.isPresent()) {
        return finding(t, malformedAt(t, known.getAsInt(), generation), "");
      }
      int lower = Math.max(headerMajor - 1, eraFloorMajor(tag));
      String atHeader = malformedAt(t, headerMajor, generation);
      if (lower >= headerMajor) {
        return finding(t, atHeader, "");
      }
      String atLower = malformedAt(t, lower, generation);
      if (atHeader != null && atLower != null) {
        return finding(t, atHeader, "");
      }
      if (atHeader == null && atLower == null) {
        return null;
      }
      return finding(
          t,
          atHeader != null ? atHeader : atLower,
          " UNDETERMINED: the enacted major is unknown to a decode-only scan (the header carries "
              + headerMajor
              + "; the ledger enacted "
              + headerMajor
              + " or "
              + lower
              + ") and the verdict differs between them; supply -D"
              + EnactedMajors.PROPERTY
              + "=<table> to decide");
    } catch (RuntimeException | StackOverflowError e) {
      return e; // not a verdict: the judge itself could not run, which a clean count cannot hide
    }
  }

  /** The malformed-script description of {@code t} at protocol major {@code major}, or null. */
  private static String malformedAt(
      ConwayBlockBody.BlockTransaction t, int major, LeiosPrototype generation) {
    return ScriptWellFormedness.describeMalformed(t.tx(), t.witnessSet(), major, generation)
        .orElse(null);
  }

  private static Throwable finding(
      ConwayBlockBody.BlockTransaction t, String malformed, String qualifier) {
    return malformed == null
        ? null
        : new IllegalStateException(
            "script well-formedness (NDC-2) " + malformed + qualifier + " in tx " + hexId(t));
  }

  private static String hexId(ConwayBlockBody.BlockTransaction t) {
    return java.util.HexFormat.of().formatHex(t.tx().txId());
  }

  private static Outcome failed(
      byte[] raw, int tag, byte[] headerCbor, EraHeaderPoint point, Throwable e) {
    if (point == null) {
      try {
        if (headerCbor == null) {
          // The refusal came before the header was split off: read it structurally, so the finding
          // still names the block.
          CborReader r = new CborReader(MemorySegment.ofArray(raw));
          r.readArrayHeader();
          r.readUInt();
          r.readArrayHeader();
          headerCbor = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        }
        point = EraHeaderPoint.fromSegwitHeader(tag, headerCbor);
      } catch (RuntimeException ignored) {
        // identity stays unknown
      }
    }
    return point == null
        ? new Outcome(tag, false, -1, NO_HASH, NO_HASH, 0, List.of(blockFinding(e)))
        : new Outcome(
            tag,
            true,
            point.slot(),
            point.headerHash(),
            point.prevHash(),
            0,
            List.of(blockFinding(e)));
  }

  private static Finding blockFinding(Throwable e) {
    return new Finding(Finding.BLOCK, e);
  }

  /**
   * The first stack frame of {@code t} inside bean's own packages, or its top frame when none is,
   * as {@code Class.method(File:line)}.
   */
  public static String firstBeanFrame(Throwable t) {
    StackTraceElement[] frames = t.getStackTrace();
    for (StackTraceElement f : frames) {
      if (f.getClassName().startsWith("com.zw3rk.bean.")) {
        return f.toString();
      }
    }
    return frames.length == 0 ? "-" : frames[0].toString();
  }
}
