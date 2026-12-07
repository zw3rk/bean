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

/**
 * The honest self-report of what the node actually enforces (HE-A3 / HE-E2, {@code
 * lode/plan/honest-enforcing-node.md}). Rendered at startup so an operator can see the true
 * per-layer × per-path posture — never a "fully validating node" claim that the wiring does not
 * back.
 *
 * <p>The facts it encodes, all verified against the code:
 *
 * <ul>
 *   <li><b>Header</b> — single-peer follow enforces only when {@code enforce} is on (the {@link
 *       HeaderMonitor} throws, HE-A1/A2); the multi-peer follow always enforces structurally (the
 *       per-peer {@code PeerHeaderValidator} excludes an invalid header from fork choice). So
 *       <b>multi-peer is the recommended enforcing topology for header structure</b> — a reject
 *       there means de-peer to a valid chain, not halt. That recommendation is about headers and
 *       nothing else: see the ledger row.
 *   <li><b>Phase-1</b> — the follow path enforces only when {@code enforce} is on ({@link
 *       BlockValidator}); the mempool always enforces.
 *   <li><b>Phase-2</b> — the follow path enforces when its resolved posture is on ({@link
 *       #resolvePhase2Enforce}; default-on under {@code enforce} since the HE-C6 flip, overridable
 *       per-layer via {@code -Dcardano.bean.phase2.enforce}, only {@code true}/{@code false} count);
 *       the mempool always enforces.
 *   <li><b>Ledger admission on the multi-peer path</b> (L-A1, 2026-09-18) — {@code
 *       BlockValidator.check}, the thing the phase-1/phase-2 "follow" column describes, runs in
 *       {@code NodeFollower} and {@code SinglePeerValidationWindow}: the <em>single-peer</em> sink.
 *       On {@code --peers} the only ledger stage before canonical publication is {@link
 *       MultiPeerBranchLedgerGate} (phase-1 and phase-2), ENFORCE by default since C5. The banner
 *       therefore gives it its own row, adds a multi-peer column to each phase row (F-P2MULTI), and
 *       under the enforce posture says plainly that the posture does not cover it.
 * </ul>
 *
 * <p>Pure and deterministic so it is unit-tested directly; {@link #print} is the I/O wrapper.
 */
public final class EnforcementPosture {

  private static final System.Logger LOG = System.getLogger(EnforcementPosture.class.getName());

  private EnforcementPosture() {}

  /**
   * Resolve whether the <b>block-path phase-2</b> validation enforces (recompute-and-reject) or
   * only monitors. HE-C6 flip (2026-06-27): with no explicit override, phase-2 <b>follows the
   * header/phase-1 enforce posture</b> (default-on under enforce) — now that the from-genesis
   * {@code is_valid} aggregate is byte-exact across all eras (HE-C5 discharged: per-epoch deployed
   * cost models + enacted protocol version made from-genesis a true oracle). An explicit {@code
   * -Dcardano.bean.phase2.enforce} value overrides — {@code =false} forces phase-2 monitor while
   * header + phase-1 still enforce (this layer's kill-switch), {@code =true} forces enforce in an
   * otherwise-monitor soak. Pure for unit testing; {@code override} is the raw system-property
   * string (null when unset). The mempool enforces phase-2 independently of this (admission cannot
   * fork).
   *
   * @param enforce the {@code BEAN_ENFORCE_VALIDATION} / {@code --enforce-validation} posture
   * @param override the {@code cardano.bean.phase2.enforce} system property, or null if unset
   */
  public static boolean resolvePhase2Enforce(boolean enforce, String override) {
    if (override == null) {
      return enforce;
    }
    String v = override.trim();
    if (v.equalsIgnoreCase("true")) {
      return true;
    }
    if (v.equalsIgnoreCase("false")) {
      return false;
    }
    // ZD156: a malformed value (e.g. "flase", "0", "") used to parse as false and silently switch
    // phase-2 to monitor while the banner still read "enforce". Only an exact "false" is the
    // kill-switch; anything else falls back to the posture, loudly.
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠ -Dcardano.bean.phase2.enforce=\"%s\" is not true/false — ignoring it; phase-2"
                + " follows the %s posture",
            override, enforce ? "enforce" : "monitor"));
    return enforce;
  }

  /**
   * Exact contextual chain-extension enforcement changes acceptance, so it requires both the
   * existing global enforce posture and an explicit owner property. It is default-OFF.
   */
  public static boolean resolveExactChainExtensions(boolean enforce, String override) {
    return enforce && override != null && Boolean.parseBoolean(override);
  }

  /**
   * Pinned Mithril roots (F4): whether a public-network snapshot boot must verify its ancillary
   * manifest and certificate chain against Bean's bundled ancillary and genesis keys, rather than
   * against the key files beside the snapshot, and whether a public follower verifies STRICT.
   * Default-ON under the enforce posture since the owner's "count first, then flip" (2026-10-14):
   * 60 of 60 published snapshots of mainnet, preprod and preview were accepted with the pin on,
   * none refused. {@code -Dcardano.bean.snapshot-roots.enforce=false} is the kill-switch; any other
   * value keeps the pin on, so a mistyped switch fails closed. The monitor posture ({@code
   * BEAN_ENFORCE_VALIDATION=0} / {@code --monitor}) also turns it off.
   *
   * @param enforce the resolved enforce posture
   * @param override the {@code cardano.bean.snapshot-roots.enforce} system property, or null if
   *     unset
   */
  public static boolean resolvePinnedSnapshotRoots(boolean enforce, String override) {
    return enforce && (override == null || !override.trim().equalsIgnoreCase("false"));
  }

  /** The kill-switch of {@link #resolvePinnedSnapshotRoots}, as an operator types it. */
  static final String PINNED_SNAPSHOT_ROOTS_KILL_SWITCH =
      "-Dcardano.bean.snapshot-roots.enforce=false";

  /**
   * Bootstrap-witness enforcement changes transaction acceptance. It therefore requires both the
   * global enforce posture and the explicit ADR-04 owner property, and is default-OFF.
   */
  public static boolean resolveBootstrapWitnesses(boolean enforce, String override) {
    return enforce && override != null && Boolean.parseBoolean(override);
  }

  /**
   * The fatal-boot message for a validation layer the {@code enforce} posture claims but the wiring
   * does not provide (A-HIGH-14). A swallowed {@code HeaderMonitor} construction failure left
   * {@code headerMonitor = null} while the banner still read "enforce (halts)": no header
   * validation on the follow path, the tip-divergence forge gate skipped, and {@code
   * resolveFollowEpochNonce(null, …)} returning null so the producer self-maintains η from the
   * snapshot seed — every forged block then carries a wrong η and is rejected, silently, forever.
   * Under enforce the boot must abort instead; monitor mode may degrade, but {@link #banner} then
   * says so.
   *
   * @param layer the layer name (e.g. {@code "Praos header validation (HeaderMonitor)"})
   * @param detail why it is not wired (usually the swallowed exception)
   */
  public static String unwiredUnderEnforceMessage(String layer, String detail) {
    return "enforce posture requires "
        + layer
        + ", which is NOT wired: "
        + detail
        + " — refusing to boot rather than reporting \"enforce (halts)\" while validating nothing"
        + " (a producer with no header monitor also loses the tip-divergence forge gate and its"
        + " follow-η source, so every block it forges carries a wrong η and is rejected). Run with"
        + " --monitor (or BEAN_ENFORCE_VALIDATION=0) to boot degraded on purpose.";
  }

  /**
   * Fail closed on a validation layer the {@code enforce} posture claims but the wiring cannot
   * provide (A-HIGH-14). Under enforce an unwired layer throws {@link IllegalStateException}
   * (message from {@link #unwiredUnderEnforceMessage}, cause preserved) so the boot aborts; in
   * monitor mode it returns and the node may run degraded — {@link #banner} reports the layer OFF.
   *
   * @param enforce the resolved enforce posture
   * @param layer the layer name (e.g. {@code "Praos header validation (HeaderMonitor)"})
   * @param wired whether the layer's object was actually constructed
   * @param cause the failure that prevented construction (may be null)
   */
  public static void requireWiredUnderEnforce(
      boolean enforce, String layer, boolean wired, Throwable cause) {
    if (!wired && enforce) {
      throw new IllegalStateException(
          unwiredUnderEnforceMessage(layer, String.valueOf(cause)), cause);
    }
  }

  /**
   * Render the posture banner from the flag alone, assuming both follow-path validators are wired.
   * Prefer {@link #banner(boolean, boolean, int, boolean, boolean, boolean)} at a real call site:
   * the flag is a request, the wiring is the fact (A-HIGH-14).
   *
   * @param enforce the {@code BEAN_ENFORCE_VALIDATION} / {@code --enforce-validation} flag
   * @param multiPeer whether the follow runs the multi-peer diffusion layer ({@code
   *     --ledger-peers})
   * @param peerCount the number of follow peers (0 for the single-peer path)
   * @param phase2Enforce whether the block-path phase-2 enforces (see {@link
   *     #resolvePhase2Enforce})
   */
  public static String banner(
      boolean enforce, boolean multiPeer, int peerCount, boolean phase2Enforce) {
    return banner(enforce, multiPeer, peerCount, phase2Enforce, true, true);
  }

  /**
   * Render the posture banner from the ACTUAL wiring (A-HIGH-14). The {@code enforce} flag is only
   * a request: the single-peer header layer enforces nothing without a {@link HeaderMonitor}, and
   * the follow phase-1/phase-2 layers enforce nothing without a {@link BlockValidator} (null unless
   * the three snapshot inputs are all present). The banner must report the layer as OFF in that
   * case — an operator who reads "enforce (halts)" off an unwired layer has no way to see that the
   * node validates nothing.
   *
   * @param headerMonitorWired whether a {@link HeaderMonitor} is wired into the single-peer follow
   * @param blockValidatorWired whether a {@link BlockValidator} is wired into the follow path
   */
  public static String banner(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired) {
    // The shipped gate default (ENFORCE since C5). Prefer the 7-arg form at a real call site — the
    // gate mode is a configured value, and this overload has to assume one.
    return banner(
        enforce,
        multiPeer,
        peerCount,
        phase2Enforce,
        headerMonitorWired,
        blockValidatorWired,
        MultiPeerBranchLedgerGate.Mode.parse(null));
  }

  /**
   * Render the banner including the <b>multi-peer ledger-admission</b> row (L-A1, 2026-09-18).
   *
   * <p>The row exists because the phase-1/phase-2 rows describe {@code BlockValidator.check}, which
   * only the single-peer follow sink calls. On {@code --peers} the sole ledger stage before
   * canonical publication is {@link MultiPeerBranchLedgerGate}. Its default is ENFORCE since C5;
   * under an explicit MONITOR it judges a branch, logs the verdict, and adopts it regardless.
   * Reporting "phase-1:
   * follow enforce (halts)" on that topology without saying so is an overclaim of exactly the kind
   * A-HIGH-14 removed for unwired layers, so the enforce posture now carries an explicit
   * not-covered line whenever the gate is anything other than installed-and-enforcing.
   *
   * @param ledgerGateMode the resolved {@link MultiPeerBranchLedgerGate.Mode} (never null; it is
   *     only consulted on the multi-peer topology, and only meaningful when {@code
   *     blockValidatorWired} — without a validator the gate is not installed at all)
   */
  public static String banner(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode) {
    return banner(
        enforce,
        multiPeer,
        peerCount,
        phase2Enforce,
        headerMonitorWired,
        blockValidatorWired,
        ledgerGateMode,
        null);
  }

  /**
   * F-SNAPWARN: the snapshot-trust row(s) for the banner. The boot resolves a Mithril verification
   * policy per role: a producer on a public magic is {@code STRICT}; a public <b>follower</b> is
   * {@code STRICT} with pinned roots under the enforce posture (F4, {@link
   * #resolvePinnedSnapshotRoots}), and {@code WARN_ONLY} when the pin is off (the monitor posture
   * or {@code -Dcardano.bean.snapshot-roots.enforce=false}). Under {@code WARN_ONLY} a missing
   * manifest is one log line and the snapshot is trusted as-is, so the banner names the policy, the
   * outcome and the pin with its kill-switch, and adds a warning line when a public-network node
   * booted from an unverified snapshot. CON-10: a {@code STRICT} boot with unpinned roots still
   * enforced the full layout, but against the snapshot's own on-disk vkey files (TOFU), so the row
   * adds a warning line instead of reading as a clean {@code STRICT} pass.
   *
   * @param policy the resolved verification policy
   * @param publicMagic whether the node targets a public Cardano network
   * @param pinnedNetwork the pinned Mithril-root network, or {@code null} when roots are not pinned
   * @param authenticated whether the loaded snapshot was cryptographically verified, or {@code
   *     null} for a snapshot-less boot
   */
  static String snapshotRow(
      MithrilSnapshotVerification.VerificationPolicy policy,
      boolean publicMagic,
      String pinnedNetwork,
      Boolean authenticated) {
    if (authenticated == null) {
      return " snapshot : none (snapshot-less boot)\n";
    }
    String rule =
        switch (policy) {
          case STRICT -> "STRICT (an unverifiable snapshot aborts the boot)";
          case WARN_ONLY -> "WARN_ONLY (an unverifiable snapshot is logged and TRUSTED)";
          case INSECURE_DEV_OVERRIDE -> "INSECURE dev override (verification skipped)";
        };
    StringBuilder b = new StringBuilder(" snapshot : ");
    b.append(rule)
        .append("  |  loaded ")
        .append(authenticated ? "verified" : "UNVERIFIED")
        .append("  |  roots ")
        .append(
            policy == MithrilSnapshotVerification.VerificationPolicy.INSECURE_DEV_OVERRIDE
                ? "not checked (verification skipped)"
                : pinnedNetwork != null
                    ? "pinned ("
                        + pinnedNetwork
                        + "), kill-switch "
                        + PINNED_SNAPSHOT_ROOTS_KILL_SWITCH
                    : publicMagic
                        ? "not pinned (pin off: --monitor / BEAN_ENFORCE_VALIDATION=0 or "
                            + PINNED_SNAPSHOT_ROOTS_KILL_SWITCH
                            + ")"
                        : "not pinned")
        .append('\n');
    if (publicMagic && !authenticated) {
      b.append(" ⚠ SNAPSHOT: this public-network node trusts a snapshot it did NOT verify.")
          .append(
              policy == MithrilSnapshotVerification.VerificationPolicy.INSECURE_DEV_OVERRIDE
                  ? " --insecure-snapshot skipped verification (a dev/test override). "
                  : " Under the enforce posture every public node fails closed here; this one has"
                      + " the pin off. ")
          .append(MithrilSnapshotVerification.fetchHint(null))
          .append('\n');
    }
    if (publicMagic
        && authenticated
        && policy == MithrilSnapshotVerification.VerificationPolicy.STRICT
        && pinnedNetwork == null) {
      // CON-10: the layout was enforced, but against the snapshot's own on-disk vkey files
      // (TOFU) — never show this as a clean STRICT pass.
      b.append(
              " ⚠ SNAPSHOT: STRICT policy verified against on-disk vkey files only (TOFU —"
                  + " bundled trust roots not pinned).")
          .append('\n');
    }
    return b.toString();
  }

  /**
   * As above plus the F-SNAPWARN snapshot-trust row ({@link #snapshotRow}); {@code snapshotRow}
   * {@code null} omits it.
   */
  public static String banner(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode,
      String snapshotRow) {
    return banner(
        enforce,
        multiPeer,
        peerCount,
        phase2Enforce,
        headerMonitorWired,
        blockValidatorWired,
        ledgerGateMode,
        snapshotRow,
        enforce,
        enforce);
  }

  /**
   * As above, with the <b>effective</b> single-peer enforcement ({@code headerEnforce}, {@code
   * phase1Enforce}) stated separately from the requested posture. The from-genesis validators may
   * be wired MONITOR under a global enforce flag (or ENFORCE under {@code
   * --enforce-from-genesis}); the banner must report the wired fact (A-HIGH-14), so the boot
   * derives both from the objects ({@link HeaderMonitor} / {@link BlockValidator}) rather than the
   * flag. On the snapshot path the two coincide with {@code enforce}, and the output is unchanged.
   */
  public static String banner(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode,
      String snapshotRow,
      boolean headerEnforce,
      boolean phase1Enforce) {
    String unwired = "OFF (not wired — no validation)";
    String headerSingle =
        !headerMonitorWired ? unwired : headerEnforce ? "enforce (halts)" : "monitor";
    String headerMulti = "enforce (de-peers)"; // PeerHeaderValidator is always enforce-mode
    String phase1Follow =
        !blockValidatorWired ? unwired : phase1Enforce ? "enforce (halts)" : "monitor";
    // HE-C6: phase-2 follow path now enforces under the posture; honest monitor caveat when off.
    // Both follow-path phases live on the BlockValidator, so an unwired validator turns BOTH off.
    String phase2Follow =
        !blockValidatorWired
            ? unwired
            : phase2Enforce ? "enforce (halts)" : "MONITOR-only (trusts is_valid)";
    String topology =
        multiPeer
            ? ("multi-peer (" + peerCount + " peer" + (peerCount == 1 ? "" : "s") + ")")
            : "single-peer";
    // L-A1: the multi-peer path's only ledger stage. Not installed at all without a validator.
    boolean ledgerGateEnforcing =
        blockValidatorWired && ledgerGateMode == MultiPeerBranchLedgerGate.Mode.ENFORCE;
    String ledgerMulti =
        !blockValidatorWired
            ? unwired
            : switch (ledgerGateMode) {
              case OFF -> "OFF (-D" + MultiPeerBranchLedgerGate.MODE_PROPERTY + "=off)";
              case MONITOR -> "MONITOR (judges, logs, ADOPTS ANYWAY)";
              case ENFORCE -> "enforce (refuses a divergent OR unjudgeable branch)";
            };
    StringBuilder b = new StringBuilder();
    b.append("══ enforcement posture ══════════════════════════════════════════\n");
    b.append(" topology : ").append(topology);
    if (!multiPeer) {
      b.append(
          "   (multi-peer --ledger-peers is the recommended enforcing topology for HEADER"
              + " structure; "
              + (ledgerGateEnforcing
                  ? "its ledger admission is the branch gate, which enforces"
                  : "it adds NO ledger admission")
              + ")");
    }
    b.append('\n');
    b.append(" header   : single-peer ")
        .append(headerSingle)
        .append("  |  multi-peer ")
        .append(headerMulti)
        .append('\n');
    // F-P2MULTI: on --peers the branch gate, not the follow sink, is the ledger stage. Say on each
    // phase row what it does with that phase, so the claim never depends on the caveat line below.
    String gateOff =
        !blockValidatorWired
            ? "multi-peer NOT EVALUATED (no validator)"
            : ledgerGateMode == MultiPeerBranchLedgerGate.Mode.OFF
                ? "multi-peer NOT EVALUATED (gate off)"
                : null;
    String gateLogs = "multi-peer gate MONITOR (logs, adopts)";
    String gateRefuses = "multi-peer gate enforce (refuses)";
    String phase1Multi = gateOff != null ? gateOff : ledgerGateEnforcing ? gateRefuses : gateLogs;
    String phase2Multi =
        gateOff != null
            ? gateOff
            : !ledgerGateEnforcing
                ? gateLogs
                : phase2Enforce ? gateRefuses : "multi-peer gate MONITOR-only (logs, adopts)";
    b.append(" phase-1  : follow ").append(phase1Follow).append("  |  mempool enforce");
    b.append(multiPeer ? "  |  " + phase1Multi : "").append('\n');
    b.append(" phase-2  : follow ").append(phase2Follow).append("  |  mempool enforce");
    b.append(multiPeer ? "  |  " + phase2Multi : "").append('\n');
    if (multiPeer) {
      // Only meaningful on --peers: off the multi-peer path this gate is never consulted.
      b.append(" ledger   : multi-peer branch gate ")
          .append(ledgerMulti)
          .append("  |  mempool enforce\n");
    }
    if (snapshotRow != null) {
      b.append(snapshotRow);
    }
    // A-HIGH-14: never let an unwired layer hide behind the flag. Name it, on its own line.
    if (!headerMonitorWired || !blockValidatorWired) {
      b.append(" ⚠ UNWIRED: ")
          .append(headerMonitorWired ? "" : "no Praos header monitor")
          .append(!headerMonitorWired && !blockValidatorWired ? " and " : "")
          .append(blockValidatorWired ? "" : "no phase-1/phase-2 block validator")
          .append(" on the follow path — that layer validates NOTHING, whatever the flag asks for")
          .append(headerMonitorWired ? ".\n" : " (a producer also loses its follow-η source).\n");
    }
    // L-A1: never let the enforce posture imply ledger admission it does not provide on this
    // topology. The phase-1/phase-2 rows are the single-peer sink; say so, on its own line, rather
    // than leaving the operator to infer it from "follow enforce (halts)".
    if (multiPeer && enforce && !ledgerGateEnforcing) {
      b.append(" ⚠ LEDGER ADMISSION (multi-peer) is NOT covered by this posture: the phase-1 /")
          .append(" phase-2 'follow' rows describe BlockValidator.check, which only the")
          .append(" SINGLE-peer sink calls. On --peers the sole ledger stage before canonical")
          .append(" publication is the branch gate above — ")
          .append(ledgerMulti)
          .append(" — so a header/body-consistent branch whose transactions break a ledger rule")
          .append(" still becomes canonical. Arm it with -D")
          .append(MultiPeerBranchLedgerGate.MODE_PROPERTY)
          .append("=enforce, which then also refuses every branch it cannot judge (a fork or")
          .append(" bootstrap branch whose exact ancestor ledger state is not retained).\n");
    }
    if (enforce) {
      // The layers that actually reject (the wired fact, not the flag): a from-genesis validator
      // wired MONITOR under this flag enforces nothing, and the note must not claim it does.
      java.util.List<String> enforcingLayers = new java.util.ArrayList<>();
      if (headerEnforce) {
        enforcingLayers.add("header");
      }
      if (phase1Enforce) {
        enforcingLayers.add("phase-1");
      }
      if (blockValidatorWired && phase2Enforce) {
        enforcingLayers.add("phase-2");
      }
      b.append(" note     : ");
      if (enforcingLayers.isEmpty()) {
        b.append(
            headerMonitorWired || blockValidatorWired
                ? "no follow-path layer enforces — every wired layer only monitors."
                : "no follow-path layer enforces — nothing is wired.");
      } else {
        b.append(String.join(" + ", enforcingLayers))
            .append(" enforce is DEFAULT-ON (rejects divergences).");
      }
      b.append(" Kill-switch:")
          .append(" BEAN_ENFORCE_VALIDATION=0 or --monitor reverts to monitor mode")
          .append(phase2Enforce ? " (phase-2 alone: -Dcardano.bean.phase2.enforce=false)" : "")
          .append(".\n");
    } else {
      b.append(
          " note     : MONITOR mode — the BEAN_ENFORCE_VALIDATION=0/--monitor kill-switch is"
              + " engaged; follow validates and LOGS divergences but does not reject. Enforce is"
              + " the default.\n");
    }
    b.append("═════════════════════════════════════════════════════════════════");
    return b.toString();
  }

  /** Print {@link #banner} to stdout (the startup self-report). */
  public static void print(
      boolean enforce, boolean multiPeer, int peerCount, boolean phase2Enforce) {
    LOG.log(System.Logger.Level.INFO, banner(enforce, multiPeer, peerCount, phase2Enforce));
  }

  /** Print the wiring-derived {@link #banner} to stdout — the real startup self-report. */
  public static void print(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired) {
    LOG.log(
        System.Logger.Level.INFO,
        banner(
            enforce, multiPeer, peerCount, phase2Enforce, headerMonitorWired, blockValidatorWired));
  }

  /** Print the wiring-derived {@link #banner} including the L-A1 ledger-admission row. */
  public static void print(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode) {
    print(
        enforce,
        multiPeer,
        peerCount,
        phase2Enforce,
        headerMonitorWired,
        blockValidatorWired,
        ledgerGateMode,
        null);
  }

  /** Print the wiring-derived {@link #banner} including the F-SNAPWARN snapshot-trust row. */
  public static void print(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode,
      String snapshotRow) {
    LOG.log(
        System.Logger.Level.INFO,
        banner(
            enforce,
            multiPeer,
            peerCount,
            phase2Enforce,
            headerMonitorWired,
            blockValidatorWired,
            ledgerGateMode,
            snapshotRow));
  }

  /**
   * Print the wiring-derived {@link #banner} with the effective single-peer enforcement (see the
   * 10-arg {@link #banner}): the boot derives both from the wired {@code HeaderMonitor} /
   * {@code BlockValidator}, so a from-genesis MONITOR under a global enforce flag reads as
   * monitor, not as enforce.
   */
  public static void print(
      boolean enforce,
      boolean multiPeer,
      int peerCount,
      boolean phase2Enforce,
      boolean headerMonitorWired,
      boolean blockValidatorWired,
      MultiPeerBranchLedgerGate.Mode ledgerGateMode,
      String snapshotRow,
      boolean headerEnforce,
      boolean phase1Enforce) {
    LOG.log(
        System.Logger.Level.INFO,
        banner(
            enforce,
            multiPeer,
            peerCount,
            phase2Enforce,
            headerMonitorWired,
            blockValidatorWired,
            ledgerGateMode,
            snapshotRow,
            headerEnforce,
            phase1Enforce));
  }
}
