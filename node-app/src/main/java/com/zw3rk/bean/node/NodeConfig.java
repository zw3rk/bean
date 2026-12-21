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

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The {@link FullNodeMain} command-line configuration — parsed once from {@code args} by {@link
 * #parse}. Defaults come from the documented {@code BEAN_*} environment variables; see the
 * per-field comments in {@link #parse} for each flag's meaning. Extracted from {@code FullNodeMain}
 * so argument parsing is one self-contained, testable responsibility.
 */
public record NodeConfig(
    String network,
    Path socket,
    Path snapshotState,
    Path shelleyGenesis,
    Path leadershipIcal,
    boolean enforceValidation,
    List<String> peers,
    int ledgerPeerTarget,
    boolean insecureSnapshot,
    Path ancillaryVkey,
    boolean producerMode,
    // --allow-debug-epoch-state: serve GetCBOR(DebugEpochState) (tag 8) even when running as a
    // producer. Default-refused on a producer: the gather materialises O(accounts + snapshots)
    // under the tracker lock and stalls block application for its whole duration (R6/F5).
    boolean allowDebugEpochState,
    List<Path> poolKeysDirs,
    int producerProtocolMajor,
    int listenPort,
    int metricsPort,
    // --metrics-bind <addr> (env BEAN_METRICS_BIND): the interface the unauthenticated /metrics
    // endpoint binds. null ⇒ loopback only (the default; A-MED-19 — it used to bind the wildcard
    // address while advertising localhost). Naming an interface is the explicit off-box opt-in.
    String metricsBind,
    // --peers-expose (env BEAN_PEERS_EXPOSE=true): publish the /peers topology JSON on an OFF-BOX
    // metrics bind. false ⇒ /peers is served on a LOOPBACK bind only and refused (403) otherwise,
    // whatever --metrics-bind says (O-PEERS). /peers is strictly more sensitive than /metrics —
    // every peer id, connection age, per-peer RTT and candidate tip of a block producer, which is
    // what a targeted eclipse needs — so it does not ride along on the metrics opt-in; the design
    // (lode/plan/remote-node-observability.md) requires it to take the STRICTER bind, never the
    // looser. Turning this on is a separate, deliberate act.
    boolean peersExpose,
    String targetSpec,
    AdmissionMode admissionMode,
    boolean forgeSpinToBoundary,
    long forgeSpinPreBoundaryMillis,
    String historyRetention,
    String immutableChunk,
    ForgeVetoMode forgeVetoMode,
    long forgeMaxSlotsBehind,
    // Stale-tip redesign 2026-11-28: whether the operator explicitly set --forge-max-slots-behind
    // (CLI or env). Explicit ⇒ the value wins verbatim as the lag threshold; unset ⇒ the threshold
    // is derived from the chain's f and forgeVetoStalePBound (ForgeSyncGate).
    boolean forgeMaxSlotsBehindSet,
    // Stale-tip redesign 2026-11-28: the veto-eligibility probability bound P — veto-eligible only
    // when (1−f)^L < P. Default 1e-4 (ForgeSyncGate.DEFAULT_STALE_TIP_P_BOUND).
    double forgeVetoStalePBound,
    long forgeLateSpinMillis,
    ForgeVetoMode aheadForkVetoMode,
    ForgeVetoMode noDeliveryVetoMode,
    long noDeliveryVetoWindowMillis,
    int followPipelineDepth,
    PeerGovernorMode peerGovernorMode,
    boolean peerSharingDiscovery,
    boolean warmPool,
    PeerRankMode peerRank,
    boolean inboundForwarded,
    boolean expectProxyHeader,
    // Topology (i) (#58): the NAT'd producer dials OUT to these relays and serves its chain over
    // the
    // authenticated connection (RelayUpstreamClient). relayAuthSkey/Cert are files holding the hex
    // relay-auth secret + cold-signed cert minted offline by RelayAuthKeygen.
    List<String> relays,
    Path relayAuthSkey,
    Path relayAuthCert,
    // FAD-11: public fan-out endpoints that must prove they carry this producer's tip before the
    // producer is allowed to forge. These are the relay's public listen ports (e.g. :3003),
    // distinct
    // from --relay's producer dial-in upstream-listen ports (e.g. :4003).
    List<String> relayHealth,
    long relayHealthTimeoutSeconds,
    // Co-located instances (T1.3 #49): the root dir for this node's db/ + snapshots (--db-dir).
    Path dbDir,
    // LF1 --leios (env BEAN_LEIOS=1): the Dijkstra era AND the Leios prototype, together (owner
    // ruling 2026-10-14). Off (the default) ⇒ a Conway node. bean's form of the stock node's
    // ExperimentalHardForksEnabled. Every Leios sub-switch below needs it (see parse).
    boolean leios,
    // M9 (Leios): --leios-produce enables live EB/vote/cert production on a Dijkstra/Leios net.
    boolean leiosProduce,
    LeiosWire leiosWire,
    // #171 Lever 2: --abandon-equal-height-fork forces the equal-height self-abandon ON for a
    // producer EVEN WITH a diffusion relay. The default gate (producerMode && relays.isEmpty())
    // disables abandon whenever --relay is present, which is fatal on magic-164: bean owns
    // a relay there yet the network still orphans its forge, so at equal height it must abandon its
    // private fork for the network branch rather than strand on a 100%-orphan fork. Preview/preprod
    // legitimately win with the relay assumption and MUST NOT flip, so this is opt-in per-net (the
    // leios supervisor sets it); preview/preprod leave it off. See abandonOwnForkAtEqualHeight().
    boolean abandonEqualHeightFork,
    // #144 follow stability: the base interval (seconds) between proactive follow-set churns — the
    // slow, meritocratic peer rotation of PeerSelection/Churn.hs (deadline 3300 s + jitter),
    // instead
    // of re-rolling 25 % of the set every ~60 s reconcile. Per-net tuning knob; 0 reverts to the
    // legacy per-reconcile fast churn. Settable via --churn-interval-seconds /
    // BEAN_CHURN_INTERVAL_SECONDS.
    int churnIntervalSeconds,
    // #110 upstream diversity: --ledger-peer-min-distinct N floors the all-ledger fill at N
    // DISTINCT
    // ledger peers even when the σ fold under-credits SPO stake and the sqrt weighting would
    // collapse
    // the sample to one hub (the leios / magic-164 single-upstream degeneration). 0 ⇒ off: the
    // stake-weighted path is byte-identical (preview/preprod leave it off). See
    // GovernorPeerProvider.
    int ledgerPeerMinDistinct,
    // #168 (LX2) --leios-header-mode auto|v1|v2 (env BEAN_LEIOS_HEADER_MODE): how a Dijkstra/Leios
    // producer chooses between the 10-field and 12-field Leios header_body (protocol_version +
    // leios_certified + leios_announcement, per cardano-ledger #5889 + ouroboros-consensus #2102).
    // DEFAULT auto ⇒ the producer AUTO-DETECTS the network's format from the headers it adopts and
    // switches its own forge with no redeploy: it stays on the 10-field header (byte-identical to
    // today, deploy-safe) until the network definitively moves to 12-field, then switches. v1/v2
    // force the 10-/12-field forge (test/override). The legacy --leios-header-v2 maps to v2. Only
    // affects a Dijkstra/Leios producer. See ForgeLoop.setLeiosHeaderMode +
    // LeiosHeaderFormatDetector.
    com.zw3rk.bean.consensus.LeiosHeaderMode leiosHeaderMode,
    // --tip-sink-api-key/--tip-sink-node-id/--tip-sink-platform: credentials this node hands to an
    // optional, separately distributed tip-event sink (the TipEventSinkProviderV1 seam), replacing
    // an external cardano-cli+curl tip-reporting unit — bean publishes its own adopted tip, not
    // a separate process shelling cardano-cli against our own socket. apiKey null/blank ⇒ reporting
    // stays fully off (no traffic, no sink opened); nodeId is optional (sinks that do not use it
    // ignore it); platform defaults to "bean". The poolId itself is NOT a flag — it is derived from
    // the loaded --pool-keys (the same cold-vkey-hash identity NodeBootstrap.ownPoolIds already
    // computes), so this only takes effect together with --producer.
    String tipSinkApiKey,
    String tipSinkNodeId,
    String tipSinkPlatform,
    // Bean-native Mithril signer (lode/plan/bean-native-mithril.md). --mithril-sign turns the
    // in-JVM
    // signer ON (default OFF, owner-gated like the forge-enforce flip): when set the node also runs
    // a
    // Mithril signer that registers the pool's per-epoch BLS key and signs CardanoDatabase beacons,
    // reusing the forge KES key (never a separate key) — retiring the external mithril-signer
    // binary.
    // --mithril-aggregator is the aggregator base URL (e.g. release-preprod/release-mainnet);
    // --mithril-party-id is the pool's registered bech32 pool1… id. A signer error never disturbs
    // forging/follow (fail-safe). Requires --pool-keys (the forge KES/opcert the signer reuses).
    boolean mithrilSign,
    String mithrilAggregator,
    String mithrilPartyId,
    // LF1 --mempool-capacity-bytes <N>: the mempool's byte budget, exact. 0 ⇒ not given: the older
    // -Dcardano.bean.mempool.bytes, else the stock node's default (2 × the block's transaction
    // capacity), else the Leios sizing for a --leios node on a Leios wire. See
    // FullNodeMain.mempoolCapacityBytes.
    long mempoolCapacityBytes,
    // LF4 --leios-min-offer-lead <slots>: upstream's LeiosMinOfferLead node setting (rc-2026w41).
    // An rc-2026w41 LeiosNotify subscriber is offered an endorser block only while its slot is at
    // least this many slots above this node's immutable tip. Default 3600, the consensus default;
    // a short-horizon test network sets its own (the release notes use 30). A Leios sub-switch.
    long leiosMinOfferLead,
    // w44 --node-config <config.json>: the network's published node configuration, read for the
    // node settings bean honours (TxSubmissionLogicVersion, TxSubmissionInitDelay,
    // EgressBudgetMbps, LeiosAdaptiveEndorsements). null ⇒ -Dcardano.bean.nodeConfig, else the
    // config.json next to --shelley-genesis when there is one. See NodeConfigFile.
    Path nodeConfigFile,
    // w44 --txsub-logic <v1|v2|TxSubmissionLogicV1|TxSubmissionLogicV2>: override of the config's
    // TxSubmissionLogicVersion (-Dcardano.bean.txsub.logic likewise). null ⇒ not given.
    String txSubmissionLogic,
    // Peras Wave P0 --peras (env BEAN_PERAS=1), default OFF: arms only the Peras codecs /
    // snapshot foundation in this wave — no voting, chain-selection, or wire behaviour changes
    // with it on, and with it off the node is byte-identical to today. Booting with it refuses
    // fail-closed unless a dijkstra-genesis.json sits beside the shelley genesis
    // (BootConfigStage), mirroring --leios. Completely independent of --leios (the Leios wire
    // and the Peras machinery share mechanisms, never semantics).
    boolean peras,
    // -Dcardano.bean.peras.cert.enforce: whether a --peras node's certificate verdicts refuse
    // blocks. Default TRUE whenever --peras is active (the Leios posture: enforcement on unless
    // explicitly observed-only); inert (false) with --peras off. Setting the property without
    // --peras refuses the boot at parse, LF1-style.
    boolean perasCertEnforce) {

  /** The Peras certificate-enforcement system property (see {@link #perasCertEnforce()}). */
  static final String PERAS_CERT_ENFORCE_PROPERTY = "cardano.bean.peras.cert.enforce";

  /**
   * The Leios wire bean opens on a follow link. {@code NONE} = open no Leios mini-protocols (forge
   * plain Dijkstra RBs only) — the conservative magic-164 setting (no Leios diffusion, just RB
   * forging). {@code CIP} = the bean-local Leios split ids ({@code 0x4C01..0x4C04}) for a
   * bean↔bean Leios network (ids 16/17 are PerasCert/PerasVote; 18/19 are the upstream demo pair).
   * {@code DEMO} = the magic-164 prototype's 2-protocol demo wire (DemoLeiosNotify mux 18 /
   * DemoLeiosFetch mux 19), over which bean diffuses its forged EBs to the prototype (#116).
   * Without {@code --leios} it is {@code NONE}, and any other value stops the boot (LF1); with
   * {@code --leios} the default is {@code CIP} (the bean↔bean devnet) and the magic-164 supervisor
   * sets {@code --leios-wire demo} for EB participation, or {@code none} to forge RBs only. NB:
   * DEMO (18/19) and CIP ({@code 0x4C01..0x4C04}) are mutually exclusive on one link. See
   * lode/research/leios/testnet-wire.md.
   */
  public enum LeiosWire {
    NONE,
    CIP,
    DEMO
  }

  /**
   * #137 forge-veto rollout mode: OFF = the legacy {@code caughtUp}/{@code onBestValidatedChain}
   * stale-tip gate (default, no behaviour change); MONITOR = the event-driven gate computes + logs
   * its FORGE/SKIP decision each led slot but forges anyway (the de-risk, data-gathering deploy —
   * never blocks); ENFORCE = the gate decides (wait briefly for a fresh tip, then forge late, else
   * skip the born-orphan). See lode/research/consensus/event-driven-forge-veto.md.
   */
  public enum ForgeVetoMode {
    OFF,
    MONITOR,
    ENFORCE;

    static ForgeVetoMode parse(String s) {
      if (s == null || s.isBlank()) {
        return OFF;
      }
      return switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
        case "off" -> OFF;
        case "monitor" -> MONITOR;
        case "enforce" -> ENFORCE;
        default ->
            throw new IllegalArgumentException("--forge-veto: off|monitor|enforce, got: " + s);
      };
    }
  }

  /**
   * Peer-selection-governor rollout mode (staged, mirrors {@link ForgeVetoMode}): OFF = the live
   * curation path ({@code MultiPeerFollower} reconcile + {@code PeerHealth} fast-evict + {@code
   * StickyPeers}) is the sole authority over which peers are followed — no governor, no behaviour
   * change (default); SHADOW = the {@link
   * com.zw3rk.bean.network.protocols.peerselection.PeerSelectionGovernor}'s would-be peer
   * decision is COMPUTED and LOGGED each reconcile cycle, side by side with what the live path did,
   * but it changes <b>nothing</b> about live peer selection (de-risk, data-gathering).
   *
   * <p>{@code flag} and {@code enforce} are <b>reserved</b> — the later stages where the governor's
   * decision would feed the followed set (flag: gate it behind a kill-switch; enforce: act on it).
   * They are <b>not yet implemented</b>; {@link #parse} throws on them so an operator cannot select
   * an unimplemented mode and silently get shadow/off semantics. See
   * lode/plan/peer-governor-rollout.md.
   */
  public enum PeerGovernorMode {
    OFF,
    SHADOW,
    FLAG,
    ENFORCE;

    static PeerGovernorMode parse(String s) {
      if (s == null || s.isBlank()) {
        return OFF;
      }
      return switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
        case "off" -> OFF;
        case "shadow" -> SHADOW;
        case "flag" -> FLAG;
        case "enforce" -> ENFORCE;
        default ->
            throw new IllegalArgumentException(
                "--peer-governor: off|shadow|flag|enforce, got: " + s);
      };
    }
  }

  /**
   * Tip-delivery peer-ranking mode (lode/plan/adoption-latency.md Part B): ADOPTION = the legacy
   * signals rank/evict peers — {@code StickyPeers} retains by adoption-recency ({@code
   * lastServedAtMillis}) and {@code PeerHealth} evicts only on the coarse 3-block/30-s gates
   * (default, no behaviour change); TIP_DELIVERY = the follow ranks retention AND adds a slow-tip
   * eviction by the per-peer <em>tip-delivery latency</em> EWMA ({@code TipDeliveryTracker}), so
   * the producer stays anchored to the fastest deliverers rather than a
   * chronically-slow-but-on-chain peer that drags its tip and loses the propagation race. The
   * tip-delivery latency is <b>always measured</b> (Increment 1); this flag only decides whether it
   * <b>drives</b> selection (Increment 3). It never touches chain adoption — {@code
   * MultiPeerSelection.bestPeer}/{@code ChainOrder} are unchanged; only which peers we keep/prefer
   * changes.
   */
  public enum PeerRankMode {
    ADOPTION,
    TIP_DELIVERY;

    static PeerRankMode parse(String s) {
      if (s == null || s.isBlank()) {
        return ADOPTION;
      }
      return switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
        case "adoption" -> ADOPTION;
        case "tip-delivery", "tip_delivery", "tipdelivery" -> TIP_DELIVERY;
        default ->
            throw new IllegalArgumentException("--peer-rank: adoption|tip-delivery, got: " + s);
      };
    }
  }

  /**
   * #171 Lever 2: the effective equal-height self-abandon policy for the multi-peer producer path
   * (wired into {@link com.zw3rk.bean.consensus.MultiPeerSelection}). A <em>producing</em>
   * multi-peer node abandons its own un-diffusable forge for the network's equal-height branch when
   * either it has no diffusion relay (the historical NAT'd-edge gate — {@code relays.isEmpty()}) OR
   * {@code --abandon-equal-height-fork} forces it on despite an owned relay (the magic-164 Leios
   * prototype testnet, where the network orphans bean's forge even though it owns a relay). A pure
   * follower never abandons (it does not forge); a relayed producer <em>without</em> the flag keeps
   * the strict VRF tiebreak (preview/preprod, which win with the relay assumption). This is the
   * single source of truth for the flag {@code FullNodeMain} passes to {@code followMultiPeer}.
   */
  public boolean abandonOwnForkAtEqualHeight() {
    return producerMode && (relays.isEmpty() || abandonEqualHeightFork);
  }

  private static final System.Logger LOG = System.getLogger(NodeConfig.class.getName());

  /**
   * LF1: the system properties that only act with the Leios prototype on, so setting one without
   * {@code --leios} stops the boot. Read from the code: the generation override ({@link
   * com.zw3rk.bean.ledger.conway.LeiosPrototype#PROPERTY}), Gate B's enforce switch ({@code
   * FoldSinkStage}), the two certificate enforce switches ({@code EbFoldingBlockSink}) and the
   * vote-time closure check's mode ({@link FullNodeMain#VOTE_VALIDATE_PROP}).
   */
  static final List<String> LEIOS_ONLY_PROPERTIES =
      List.of(
          com.zw3rk.bean.ledger.conway.LeiosPrototype.PROPERTY,
          FoldSinkStage.EB_ENFORCE_PROPERTY,
          "cardano.bean.leios.cert.enforce",
          "cardano.bean.leios.cert.structural.enforce",
          FullNodeMain.VOTE_VALIDATE_PROP);

  /**
   * LF1: the dev/test override that lets {@code --leios} run on a public Cardano network magic,
   * shaped like {@code BEAN_ALLOW_PUBLIC_PRODUCER_PROTOCOL_MAJOR_OVERRIDE} ({@link
   * ProducerWiring#validateProtocolMajorOverride}).
   */
  static final String ALLOW_PUBLIC_NETWORK_LEIOS_ENV = "BEAN_ALLOW_PUBLIC_NETWORK_LEIOS";

  /**
   * LF1: refuse the Leios sub-switches given without {@code --leios}. Each of them acts only with
   * the prototype on, so honouring one on a Conway node would half-switch the prototype on, and
   * ignoring it would let an operator believe a setting is in force that is not. {@code
   * --leios-wire none} and a Conway {@code --protocol-major} are not in {@code given}: they ask for
   * nothing the flag gates.
   *
   * @param given the sub-switches the command line, environment and system properties set, each as
   *     the operator wrote it
   */
  static void requireLeiosForSubSwitches(boolean leios, List<String> given) {
    if (leios || given.isEmpty()) {
      return;
    }
    throw new IllegalArgumentException(
        "Leios sub-switch given without --leios: "
            + String.join(", ", given)
            + ". It acts only with the Dijkstra era and the Leios prototype on: add --leios (or"
            + " BEAN_LEIOS=1) on a Leios network, or remove it.");
  }

  /**
   * LF1: refuse {@code --leios} on a public Cardano network magic (mainnet 764824073, PreProd 1,
   * Preview 2), none of which has a Dijkstra era; the stock node leaves {@code
   * ExperimentalHardForksEnabled} off there. {@link #ALLOW_PUBLIC_NETWORK_LEIOS_ENV} overrides it
   * for a deliberate dev/test run and says so at WARNING.
   */
  static void refuseLeiosOnPublicNetwork(long networkMagic, boolean allowOverride) {
    if (!NetworkTarget.isPublicCardanoMagic(networkMagic)) {
      return;
    }
    if (allowOverride) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 WARNING: allowing --leios on public network magic=%d because %s is set (dev/test"
                  + " only)",
              networkMagic, ALLOW_PUBLIC_NETWORK_LEIOS_ENV));
      return;
    }
    throw new IllegalArgumentException(
        "--leios is refused on a public Cardano network (magic "
            + networkMagic
            + "): it has no Dijkstra era and no Leios prototype. Remove --leios (and BEAN_LEIOS),"
            + " or set "
            + ALLOW_PUBLIC_NETWORK_LEIOS_ENV
            + "=1 only for a deliberate dev/test run.");
  }

  /** The Peras boot banner line: say whether Peras is on, its enforce posture, and nothing more. */
  static String perasBanner(boolean peras, boolean perasCertEnforce) {
    return peras
        ? "🍐 Peras: ON (--peras) — Wave P0 codecs/snapshot foundation armed, cert.enforce="
            + perasCertEnforce
            + "; no voting/chain-selection/wire change yet"
        : "🍐 Peras: off (no --peras) — no Peras behaviour anywhere";
  }

  /**
   * Resolve {@code -Dcardano.bean.peras.cert.enforce} for a boot: default {@code true} when {@code
   * --peras} is active (matching the Leios cert-enforce posture), inert {@code false} without it,
   * and a refusal when the property is set without the flag (LF1 discipline: a switch that acts
   * only with its feature on must not be settable on a node where it silently does nothing). A
   * value other than {@code true}/{@code false} (trimmed, case-insensitive) refuses the boot.
   */
  static boolean resolvePerasCertEnforce(boolean peras, String propertyValue) {
    if (propertyValue == null) {
      return peras;
    }
    if (!peras) {
      throw new IllegalArgumentException(
          "Peras sub-switch given without --peras: -D" + PERAS_CERT_ENFORCE_PROPERTY
              + ". It acts only with Peras on: add --peras on a Dijkstra/Peras network, or remove"
              + " it.");
    }
    String trimmed = propertyValue.trim();
    if (trimmed.equalsIgnoreCase("true")) {
      return true;
    }
    if (trimmed.equalsIgnoreCase("false")) {
      return false;
    }
    throw new IllegalArgumentException(
        "-D" + PERAS_CERT_ENFORCE_PROPERTY + " must be true or false, got: " + propertyValue);
  }

  /** LF1: the one boot banner line that says whether the Leios prototype is on. */
  static String leiosBanner(boolean leios) {
    return leios
        ? "🌿 Leios prototype: ON (--leios) — the Dijkstra era and the Leios prototype are"
            + " enabled; protocol-major ceiling 12"
        : "🌿 Leios prototype: off — a Conway node, protocol-major ceiling 11 (--leios or"
            + " BEAN_LEIOS=1 enables the Dijkstra era and the Leios prototype)";
  }

  /**
   * The boot banner line for the multi-peer header pipeline depth in force. The default (16) is the
   * fast path; depth 1 is the synchronous backup, reachable by {@code --follow-pipeline-depth 1} or
   * {@code BEAN_FOLLOW_PIPELINE_DEPTH=1}.
   */
  static String followPipelineDepthBanner(int depth) {
    return depth == 1
        ? "follow pipeline depth: 1 (synchronous backup; the default is 16)"
        : "follow pipeline depth: " + depth;
  }

  /** Parse the command-line arguments into a {@link NodeConfig}. */
  public static NodeConfig parse(String[] args) {
    return parse(args, System.getenv());
  }

  /**
   * As {@link #parse(String[])}, with the environment supplied by the caller instead of the live
   * process environment. The test seam for env-sourced flags (e.g. {@code
   * BEAN_FORGE_MAX_SLOTS_BEHIND}): pass a map, never mutate the real environment. A missing key
   * reads exactly like an unset variable ({@code null}).
   */
  static NodeConfig parse(String[] args, Map<String, String> env) {
    String network = "preview";
    Path socket = null;
    Path snapshotState = null; // optional Conway snapshot `state` file → real pparams over N2C
    // --shelley-genesis <file>: for a snapshot-less create-testnet-data net (the magic-164 Leios
    // devnet) — seed the UTxO from its initialFunds + follow from genesis, so query utxo + submit
    // work over node.socket with no Mithril snapshot. Ignored when --snapshot is given.
    Path shelleyGenesis = null;
    // --leadership-ical <file>: emit our pools' leadership schedule for the UPCOMING epoch
    // (computed
    // from the live η + σ the producer forges with) to an iCalendar file, refreshed each epoch.
    // Requires --producer + --ledger-peers (the live next-epoch η source). null ⇒ off.
    Path leadershipIcal = null;
    // HE-A5 + HE-B6 enforce flip (2026-06-23): header + phase-1 enforce is now DEFAULT-ON. The
    // HeaderMonitor and the phase-1 block monitor REJECT a followed header/block bean's validation
    // would reject (single-peer halts-and-alerts; multi-peer de-peers — §4 of the runbook), rather
    // than only logging the divergence. Gated on: the synthetic enforce soak
    // (SyntheticEnforceSoakIT
    // — production HeaderMonitor in enforce mode over settled boundaries + injected duplicate
    // re-delivery, 0 false-rejects), the from-genesis VRF + nonce chain (GenesisVrfReplay, all
    // boundaries), the G1 idempotency regression, and the live oracle-match enforce soaks (Preprod
    // e293→tip incl. PV10→PV11, Preview e1325→tip, 0 real rejects). See
    // lode/runbooks/enforcement-flips.md. KILL-SWITCH: BEAN_ENFORCE_VALIDATION=0 (or --monitor)
    // reverts to monitor mode.
    boolean enforceValidation = !isEnvFalse(env.get("BEAN_ENFORCE_VALIDATION"));
    // --peers host:port,host:port (experimental): follow MULTIPLE peers and run bean's own Praos
    // fork choice across their candidate chains (MultiPeerFollower) instead of trusting one peer
    // (NodeFollower). OFF by default — gate it on the fork-choice soak. Requires --snapshot (the
    // per-peer header validators are seeded from the snapshot). Stage 1: each peer connection also
    // diffuses (serves our chain so forged blocks propagate + push/pull the shared mempool).
    List<String> peers = List.of();
    // --ledger-peers N (P2P): curate the multi-peer follow set from the ledger — the --peers roots
    // plus N stake-weighted, DNS-resolved ledger-pool relays (GovernorPeerProvider). Requires
    // --snapshot (the ledger-state tracker supplies pool stake + relays). 0 ⇒ off.
    int ledgerPeerTarget = 0;
    // #110: minimum DISTINCT ledger upstreams the all-ledger fill must reach (0 ⇒ off). Env default
    // BEAN_LEDGER_PEER_MIN_DISTINCT; --ledger-peer-min-distinct overrides. leios sets it (magic-164
    // σ under-credit collapses the sqrt-weighted sample); preview/preprod leave it 0 (unchanged).
    int ledgerPeerMinDistinct =
        parseIntEnv(
            "BEAN_LEDGER_PEER_MIN_DISTINCT", env.get("BEAN_LEDGER_PEER_MIN_DISTINCT"), 0);
    // ADR-0013 track 1/2: verify the snapshot's Mithril ancillary signature, certificate chain,
    // beacon binding, and digests before trusting it. Public-network producers fail closed unless
    // these artifacts verify. --insecure-snapshot (or BEAN_INSECURE_SNAPSHOT=1) skips verification
    // only for devnets/hand-built snapshots; public producers additionally require the explicit
    // dev/test override BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1.
    boolean insecureSnapshot = isEnvTrue(env.get("BEAN_INSECURE_SNAPSHOT"));
    Path ancillaryVkey = null;
    // --producer (G7): forge blocks as a stake pool on the followed/validated tip, using the live η
    // + this pool's live σ. Loads the pool keys from --pool-keys (default wallet/<network>). Forges
    // only slots the pool leads — needs active stake on a real network (a sole-pool devnet leads
    // every eligible slot). Requires --snapshot (the producer seeds η/σ from it).
    boolean producerMode = false;
    boolean allowDebugEpochState = false;
    // --pool-keys accepts one or more key dirs (comma-separated, or the flag repeated): one
    // producer
    // per pool, all sharing the ChainDb + the live follow-η, each with its own σ/VRF/opcert (Q3
    // multi-pool — delegate stake to several bean pools for more leader slots). Empty ⇒
    // wallet/<net>.
    List<Path> poolKeysDirs = new ArrayList<>();
    // The protocol-version major to forge at (must equal the network's enacted major, e.g. 11 on
    // current Preview). A real CLI arg, NOT a -D: gradle does not forward arbitrary -D system
    // properties to the node's forked JVM (only a hardcoded allow-list), so -D silently does
    // nothing. -1 ⇒ fall back to ForgeServeMain.forgeProtocolMajor() (the devnet default / its own
    // -D, which the standalone forge-serve task does honour).
    int producerProtocolMajor = -1;
    // --listen <port> (Stage 3 inbound): accept inbound N2N peers and serve each our selected chain
    // (RelayServer) so the network can sync our forged blocks by dialing us — the reliable
    // diffusion
    // path for a registered, reachable relay address. 0 ⇒ off (outbound-only; Stage 0 still
    // diffuses
    // best-effort over the outbound duplex). Behind NAT, pair with a public forward (e.g. an SSH
    // tunnel from a reachable host) that delivers inbound connections to this port.
    int listenPort = 0;
    // --metrics-port <port> (live performance, lode/plan/live-performance-framework.md §4 C8):
    // expose the bean.block propagation/adoption CDFs + resource gauges on /metrics (Prometheus
    // text via the JDK httpserver — no new dependency) and print a periodic one-line summary. 0 ⇒
    // off (zero overhead: no RecordingStream is opened; the per-block follow log is unchanged).
    int metricsPort = parseIntEnv("BEAN_METRICS_PORT", env.get("BEAN_METRICS_PORT"), 0);
    // --metrics-bind <addr> (env BEAN_METRICS_BIND): the interface the /metrics server binds
    // (A-MED-19). null ⇒ LOOPBACK ONLY, the safe default — the endpoint is unauthenticated
    // telemetry (tip, adoption/propagation CDFs, per-peer ingest liveness), and it used to bind the
    // WILDCARD address while the startup line advertised `http://localhost:PORT/metrics`, inviting
    // an operator to skip the firewall rule. Exposing it off-box is an explicit opt-in: name the
    // interface (e.g. a private-vSwitch address like 20.0.0.21, or 0.0.0.0 for every interface),
    // and the startup line then states the REAL bind address plus an unauthenticated warning.
    String metricsBind = trimToNull(env.get("BEAN_METRICS_BIND"));
    // --peers-expose (env BEAN_PEERS_EXPOSE=true): the SEPARATE opt-in that publishes the /peers
    // topology JSON on an off-box metrics bind (O-PEERS). Default false: an operator who moves
    // /metrics to a private vSwitch address must not thereby publish their producer's peer graph.
    boolean peersExpose = "true".equalsIgnoreCase(trimToNull(env.get("BEAN_PEERS_EXPOSE")));
    // --target host:port:magic overrides the named-network relay — to follow a specific relay or a
    // local devnet (e.g. 127.0.0.1:3001:42), as the multi-node perf-cluster harness does. --network
    // stays the label (db dir + era config); without --snapshot a devnet target is follow-only.
    // --target peerless:<magic> (e.g. peerless:42) names no upstream: the node boots with that
    // magic and never dials — the peerless workbench node0 shape (no self-dial).
    String targetSpec = null;
    // --admission-mode strict|lenient: how the mempool disposes of an invalid tx. STRICT (default)
    // drops it; LENIENT surfaces it (incl. malformed/invalid) to a passive observer instead of
    // dropping silently — the substrate for a passive listener. Neither admits invalid txs to the
    // forge/diffuse set. Settable via BEAN_ADMISSION_MODE.
    AdmissionMode admissionMode = AdmissionMode.parse(env.get("BEAN_ADMISSION_MODE"));
    // --forge-spin-to-boundary (#71): the producer's per-slot wakeup is Thread.sleep, which
    // overshoots the slot boundary by the OS timer granularity (~12 ms under macOS timer
    // coalescing) — the `wake` term in forge-metrics. When enabled, the loop instead sleeps to
    // forgeSpinPreBoundaryMillis BEFORE the boundary, then busy-spins (Thread.onSpinWait) the
    // remainder for a precise wakeup, trading a little CPU for ~0 ms wake. OFF by default (a busy
    // spin per pool per slot is not free). The pre-boundary window must EXCEED the sleep overshoot,
    // else the sleep lands past the boundary and the spin never engages — default 15 ms clears the
    // observed ~12 ms; raise it (or lower if a host wakes tighter) by watching forge-metrics
    // wake_ms.
    boolean forgeSpinToBoundary = isEnvTrue(env.get("BEAN_FORGE_SPIN_TO_BOUNDARY"));
    long forgeSpinPreBoundaryMillis =
        parseIntEnv(
            "BEAN_FORGE_SPIN_PRE_BOUNDARY_MS",
            env.get("BEAN_FORGE_SPIN_PRE_BOUNDARY_MS"),
            15);
    // --history-retention <months|days|hours|epochs|slots|none> (ADR-0020): bound the on-disk block
    // store by GC'ing settled segments older than the window. null/none ⇒ archival (keep all). The
    // window is frontier-relative (prunes during catch-up too), rounded up to a chunk boundary.
    String historyRetention = null;
    // --immutable-chunk <512MB|1GB|1epoch|Nslots|Nh> (ADR-0020): the block-store segment size.
    // null ⇒ default 512MB byte budget that also breaks at the epoch boundary (epoch-aligned
    // chunks).
    String immutableChunk = null;
    // --forge-veto <off|monitor|enforce> + --forge-max-slots-behind <K> +
    // --forge-veto-stale-p-bound <P> + --forge-late-spin-ms <W> (#137, stale-tip redesign
    // 2026-11-28): the event-driven forge veto. The stale-tip lag threshold is DERIVED from the
    // chain's active-slot coefficient f (genesis) and the bound P — the smallest L with
    // (1−f)^L < P (f=0.05, P=1e-4 ⇒ L=180) — unless the operator explicitly set K (CLI or env),
    // which wins verbatim. W = millis past the leader slot to wait (woken by a fresh tip) before
    // skipping. Defaults: OFF (no behaviour change), P=1e-4, W=2000 (< the Δ=5s VRF-tiebreak
    // window). See ForgeSyncGate.
    ForgeVetoMode forgeVetoMode = ForgeVetoMode.parse(env.get("BEAN_FORGE_VETO"));
    String forgeMaxSlotsBehindEnv = env.get("BEAN_FORGE_MAX_SLOTS_BEHIND");
    long forgeMaxSlotsBehind = parseIntEnv("BEAN_FORGE_MAX_SLOTS_BEHIND", forgeMaxSlotsBehindEnv, 45);
    boolean forgeMaxSlotsBehindSet = trimToNull(forgeMaxSlotsBehindEnv) != null;
    double forgeVetoStalePBound =
        parseDoubleEnv(
            "BEAN_FORGE_VETO_STALE_P_BOUND",
            env.get("BEAN_FORGE_VETO_STALE_P_BOUND"),
            ForgeSyncGate.DEFAULT_STALE_TIP_P_BOUND);
    long forgeLateSpinMillis =
        parseIntEnv("BEAN_FORGE_LATE_SPIN_MS", env.get("BEAN_FORGE_LATE_SPIN_MS"), 2_000);
    // leios-512 fix #1 (lode/plan/forge-veto-ahead-on-private-fork.md): an INDEPENDENT
    // AHEAD-on-a-private-fork forge veto, default OFF (owner-gated MONITOR→ENFORCE). Kept separate
    // from --forge-veto because that flag's legacy skips are active in OFF; this must ship OFF.
    ForgeVetoMode aheadForkVetoMode =
        ForgeVetoMode.parse(env.get("BEAN_FORGE_VETO_AHEAD_FORK"));
    // Forge-on-partition guard (b): suppress a leader slot once no network-delivered block has
    // landed for the window, default OFF (owner-gated MONITOR→ENFORCE). It fires behind
    // or level, where frozen peer views keep evidence-gated vetoes quiet.
    ForgeVetoMode noDeliveryVetoMode =
        ForgeVetoMode.parse(env.get("BEAN_FORGE_NO_DELIVERY_VETO"));
    long noDeliveryVetoWindowMillis =
        parseIntEnv(
            "BEAN_FORGE_NO_DELIVERY_WINDOW_MS",
            env.get("BEAN_FORGE_NO_DELIVERY_WINDOW_MS"),
            (int) ForgeSyncGate.NO_DELIVERY_FORGE_VETO_WINDOW_MILLIS);
    // --follow-pipeline-depth <N> (env BEAN_FOLLOW_PIPELINE_DEPTH): the multi-peer follow's
    // pipelined-ChainSync window depth per peer (adoption-latency.md). 16 (default, the fast path;
    // owner directive 2026-10-07, lode/plan/2026-10-07-fast-sync-node-default.md W1) keeps up to 16
    // MsgRequestNext in flight per peer so a header backlog drains in ~one RTT per window, cutting
    // the recovery lag that makes the producer forge on a stale (orphaned) tip. 1 is the BACKUP:
    // the legacy synchronous consume loop, byte-identical to the pre-pipelining follow. The library
    // default of MultiPeerConfig.Builder stays 1 (unit-test fixtures stay synchronous).
    int followPipelineDepth =
        parseIntEnv("BEAN_FOLLOW_PIPELINE_DEPTH", env.get("BEAN_FOLLOW_PIPELINE_DEPTH"), 16);
    // --peer-governor <off|shadow> (peer-selection-governor rollout, SHADOW stage): OFF (default,
    // no behaviour change) ⇒ the live curation path is the sole peer-selection authority; SHADOW ⇒
    // the PeerSelectionGovernor's would-be decision is computed + LOGGED each reconcile cycle but
    // changes nothing about which peers are followed. flag/enforce are reserved (parse throws). See
    // lode/plan/peer-governor-rollout.md. Settable via BEAN_PEER_GOVERNOR.
    PeerGovernorMode peerGovernorMode = PeerGovernorMode.parse(env.get("BEAN_PEER_GOVERNOR"));
    // --peer-rank <adoption|tip-delivery> (env BEAN_PEER_RANK): rank/evict followed peers by
    // tip-delivery latency (Increment 3 of adoption-latency.md Part B). ADOPTION (default) ⇒
    // byte-identical selection; TIP_DELIVERY ⇒ StickyPeers retains the fastest deliverers +
    // PeerHealth
    // adds a slow-tip eviction. Instant-revertible (the pipelining de-risk pattern). Never touches
    // chain adoption (bestPeer/ChainOrder). Only meaningful with --ledger-peers (a curated follow).
    PeerRankMode peerRank = PeerRankMode.parse(env.get("BEAN_PEER_RANK"));
    // #100: live PeerSharing client discovery — ask established peers for the peers they know and
    // blend the routable results into the follow set. Opt-in (default off) so the default follow
    // path is unchanged; only meaningful with --ledger-peers (it blends into that follow set).
    boolean peerSharingDiscovery = false;
    // #64 --warm-pool (env BEAN_WARM_POOL): the warm/hot follow-loop split. OFF (default) ⇒ every
    // connected peer consumes the chain (Stage-1 hot=wanted) — byte-identical to today's flat
    // connect-all follow. ON ⇒ oversample the ledger-peer set to ~1.5× and only promote the best
    // HOT_TARGET to a consuming "hot" peer; the rest stay "warm" (connected + diffusing our chain,
    // not consuming theirs). See lode/plan/peer-governor-rollout.md.
    boolean warmPool = isEnvTrue(env.get("BEAN_WARM_POOL"));
    // #63 --inbound-forwarded: the producer's inbound peers arrive behind a WG/SSH forwarder that
    // collapses every remote peer to one source IP, so the per-IP eclipse cap would throttle the
    // whole legitimate surface. When set, RelayServer waives the per-IP cap (as it does for the
    // reverse-SSH loopback tunnel). OFF (default) keeps the eclipse cap for direct inbound.
    boolean inboundForwarded = false;
    // --expect-proxy-header (env BEAN_EXPECT_PROXY_HEADER): read HAProxy PROXY v1/v2 on inbound
    // N2N so the peer label is the real client IP. Default off — byte-identical un-proxied accept.
    boolean expectProxyHeader = isEnvTrue(env.get("BEAN_EXPECT_PROXY_HEADER"));
    // Topology (i) (#58): relays the producer dials out to + serves its chain over
    // (RelayUpstreamClient).
    List<String> relays = List.of();
    Path relayAuthSkey = null;
    Path relayAuthCert = null;
    List<String> relayHealth = List.of();
    long relayHealthTimeoutSeconds =
        parseIntEnv(
            "BEAN_RELAY_HEALTH_TIMEOUT_SECONDS",
            env.get("BEAN_RELAY_HEALTH_TIMEOUT_SECONDS"),
            90);
    // --db-dir <path> (T1.3 #49): the per-node state directory under which EVERYTHING this instance
    // owns lives — ChainDb (immutable/volatile), the off-heap UTxO base, the LSM overlay + its
    // point
    // file, the derived N2C socket, dumps. Lets N co-located bean instances share a host without
    // colliding. null ⇒ FullNodeMain falls back to its historical `db/<network>` default, so an
    // existing deployment that omits the flag is byte-identical.
    Path dbDir = null;
    // LF1 --leios (env BEAN_LEIOS=1): the Dijkstra era and the Leios prototype, default OFF. The
    // sub-switches that only act with it on are collected as the operator wrote them, so a boot
    // without the flag can refuse them by name (requireLeiosForSubSwitches, after argv).
    boolean leios = isEnvTrue(env.get("BEAN_LEIOS"));
    // Peras Wave P0 --peras (env BEAN_PERAS=1): default OFF, independent of --leios. Off ⇒ zero
    // behavioural change anywhere. On ⇒ the boot refuses fail-closed without a
    // dijkstra-genesis.json beside the shelley genesis (BootConfigStage), mirroring --leios.
    boolean peras = isEnvTrue(env.get("BEAN_PERAS"));
    List<String> leiosSubSwitches = new ArrayList<>();
    // --leios-produce (M9 T2 live): turn this producer into a full Ouroboros Leios participant —
    // forge Endorser Blocks from the mempool, serve + diffuse them, cast committee votes, aggregate
    // a quorum certificate, and embed it on-chain in the Dijkstra ranking block
    // (LeiosProducerService
    // + ForgeLoop.setLeiosCertSource). DEFAULT OFF: with the flag absent the node forges plain
    // Dijkstra RBs with a null leios_cert and opens no Leios mini-protocols — byte-for-byte the
    // pre-Leios behaviour, so a magic-164 node built from this branch is unaffected. Only
    // meaningful
    // together with --producer (it has no effect on a non-forging node). Settable via
    // BEAN_LEIOS_PRODUCE.
    boolean leiosProduce = isEnvTrue(env.get("BEAN_LEIOS_PRODUCE"));
    // LF1: null ⇒ not given; after argv it becomes NONE without --leios, CIP (the bean↔bean devnet
    // default) with it.
    LeiosWire leiosWire = null;
    // #171 Lever 2 --abandon-equal-height-fork (env BEAN_ABANDON_EQUAL_HEIGHT_FORK): force the
    // equal-height self-abandon ON for a producer that owns a --relay (the leios/magic-164 case).
    // OFF by default so preview/preprod keep the strict VRF tiebreak they win with the relay
    // assumption; only the leios supervisor sets it. See abandonOwnForkAtEqualHeight().
    boolean abandonEqualHeightFork = isEnvTrue(env.get("BEAN_ABANDON_EQUAL_HEIGHT_FORK"));
    // #144 --churn-interval-seconds <N> (env BEAN_CHURN_INTERVAL_SECONDS): the base gap between
    // proactive follow-set churns. Default 3300 (the PeerSelection/Churn.hs deadline cadence) ⇒ the
    // follow set is fully sticky between churns and rotates only a small reference fraction
    // (coldest
    // deliverers first) once per ~55 min, so the peer serving the current tip is not thrashed out.
    // 0 ⇒ revert to the legacy 25 %-every-reconcile fast churn (instant rollback). DEAD peers are
    // still evicted fast by PeerHealth regardless — this knob governs only the proactive rotation.
    int churnIntervalSeconds =
        parseIntEnv(
            "BEAN_CHURN_INTERVAL_SECONDS", env.get("BEAN_CHURN_INTERVAL_SECONDS"), 3300);
    // #168 (LX2) --leios-header-mode auto|v1|v2 (env BEAN_LEIOS_HEADER_MODE): DEFAULT auto ⇒ the
    // deployed forge auto-detects the network format and stays byte-identical to today (10-field)
    // until the network moves. The legacy --leios-header-v2 / BEAN_LEIOS_HEADER_V2 maps to v2. See
    // the record-field comment above.
    com.zw3rk.bean.consensus.LeiosHeaderMode leiosHeaderMode =
        com.zw3rk.bean.consensus.LeiosHeaderMode.parse(
            env.get("BEAN_LEIOS_HEADER_MODE"));
    if (isEnvTrue(env.get("BEAN_LEIOS_HEADER_V2"))) {
      leiosHeaderMode = com.zw3rk.bean.consensus.LeiosHeaderMode.V2; // legacy env → v2
    }
    if (leiosProduce) {
      leiosSubSwitches.add("BEAN_LEIOS_PRODUCE");
    }
    if (trimToNull(env.get("BEAN_LEIOS_HEADER_MODE")) != null) {
      leiosSubSwitches.add("BEAN_LEIOS_HEADER_MODE");
    }
    if (isEnvTrue(env.get("BEAN_LEIOS_HEADER_V2"))) {
      leiosSubSwitches.add("BEAN_LEIOS_HEADER_V2");
    }
    // --tip-sink-api-key (env BEAN_TIP_SINK_API_KEY, preferred): read the secret from the
    // environment by default, NOT argv — a CLI arg is visible to any local user via `ps`/
    // `/proc/<pid>/cmdline`, so a secret must never have to be spelled on the command line.
    // --tip-sink-api-key remains available as an explicit override (e.g. local testing).
    String tipSinkApiKey = trimToNull(env.get("BEAN_TIP_SINK_API_KEY"));
    String tipSinkNodeId = trimToNull(env.get("BEAN_TIP_SINK_NODE_ID"));
    String tipSinkPlatform = trimToNullOr(env.get("BEAN_TIP_SINK_PLATFORM"), "bean");
    // Bean-native Mithril signer — OFF by default (BEAN_MITHRIL_SIGN kill-switch to preset on).
    boolean mithrilSign = isEnvTrue(env.get("BEAN_MITHRIL_SIGN"));
    String mithrilAggregator = env.get("BEAN_MITHRIL_AGGREGATOR");
    String mithrilPartyId = env.get("BEAN_MITHRIL_PARTY_ID");
    // LF1 --mempool-capacity-bytes <N> (exact bytes, N >= 1): 0 ⇒ not given (see the record field).
    long mempoolCapacityBytes = 0;
    // LF4 --leios-min-offer-lead <slots> (N >= 0): see the record field.
    long leiosMinOfferLead =
        com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferDiscipline
            .DEFAULT_MIN_OFFER_LEAD;
    Path nodeConfigFile = null;
    String txSubmissionLogic = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--relay" -> relays = parseCommaList("--relay", args[++i]);
        case "--relay-auth-skey" -> relayAuthSkey = Path.of(args[++i]);
        case "--relay-auth-cert" -> relayAuthCert = Path.of(args[++i]);
        case "--relay-health" -> relayHealth = parseCommaList("--relay-health", args[++i]);
        case "--relay-health-timeout-seconds" ->
            relayHealthTimeoutSeconds = Long.parseLong(args[++i]);
        case "--target" -> targetSpec = args[++i];
        case "--socket" -> socket = Path.of(args[++i]);
        case "--listen" -> listenPort = parsePortFlag("--listen", args[++i]);
        case "--metrics-port" -> metricsPort = parsePortFlag("--metrics-port", args[++i]);
        case "--metrics-bind" -> metricsBind = trimToNull(args[++i]);
        case "--peers-expose" -> peersExpose = true;
        // HC31: the debug trace log on phase-2 failure explanations (read per failure).
        case "--plutus-trace-failures" ->
            setPropertyOnce(
                com.zw3rk.bean.ledger.conway.Phase2Validator.TRACE_FAILURES_PROPERTY, "true");
        case "--snapshot" -> snapshotState = Path.of(args[++i]);
        case "--shelley-genesis" -> shelleyGenesis = Path.of(args[++i]);
        case "--leadership-ical" -> leadershipIcal = Path.of(args[++i]);
        case "--enforce-validation" -> enforceValidation = true;
        case "--monitor", "--no-enforce-validation" -> enforceValidation = false; // kill-switch
        case "--peers" -> peers = parseCommaList("--peers", args[++i]);
        case "--ledger-peers" -> ledgerPeerTarget = Integer.parseInt(args[++i]);
        case "--ledger-peer-min-distinct" -> ledgerPeerMinDistinct = Integer.parseInt(args[++i]);
        case "--insecure-snapshot" -> insecureSnapshot = true;
        case "--mithril-ancillary-vkey" -> ancillaryVkey = Path.of(args[++i]);
        case "--producer" -> producerMode = true;
        case "--allow-debug-epoch-state" -> allowDebugEpochState = true;
        case "--pool-keys" -> {
          for (String d : parseCommaList("--pool-keys", args[++i])) {
            poolKeysDirs.add(Path.of(d));
          }
        }
        case "--protocol-major" -> {
          producerProtocolMajor = Integer.parseInt(args[++i]);
          // A Dijkstra major (or above) is a Leios sub-switch; a Conway major is not.
          if (producerProtocolMajor
              >= com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA.protocolMajorLow()) {
            leiosSubSwitches.add("--protocol-major " + producerProtocolMajor);
          }
        }
        case "--admission-mode" -> admissionMode = AdmissionMode.parse(args[++i]);
        case "--forge-spin-to-boundary" -> forgeSpinToBoundary = true;
        case "--forge-spin-pre-boundary-ms" ->
            forgeSpinPreBoundaryMillis = Long.parseLong(args[++i]);
        case "--history-retention" -> historyRetention = args[++i];
        case "--immutable-chunk" -> immutableChunk = args[++i];
        case "--forge-veto" -> forgeVetoMode = ForgeVetoMode.parse(args[++i]);
        case "--forge-veto-ahead-fork" -> aheadForkVetoMode = ForgeVetoMode.parse(args[++i]);
        case "--forge-no-delivery-veto" -> noDeliveryVetoMode = ForgeVetoMode.parse(args[++i]);
        case "--forge-no-delivery-window-ms" ->
            noDeliveryVetoWindowMillis = Long.parseLong(args[++i]);
        case "--forge-max-slots-behind" -> {
          forgeMaxSlotsBehind = Long.parseLong(args[++i]);
          forgeMaxSlotsBehindSet = true;
        }
        case "--forge-veto-stale-p-bound" -> forgeVetoStalePBound = Double.parseDouble(args[++i]);
        case "--forge-late-spin-ms" -> forgeLateSpinMillis = Long.parseLong(args[++i]);
        case "--follow-pipeline-depth" -> followPipelineDepth = Integer.parseInt(args[++i]);
        case "--peer-governor" -> peerGovernorMode = PeerGovernorMode.parse(args[++i]);
        case "--peer-sharing-discovery" -> peerSharingDiscovery = true;
        case "--warm-pool" -> warmPool = true;
        case "--peer-rank" -> peerRank = PeerRankMode.parse(args[++i]);
        case "--inbound-forwarded" -> inboundForwarded = true;
        case "--expect-proxy-header" -> expectProxyHeader = true;
        // DNS resolver tuning (TP-2/3/4) — mapped to system properties read statically by
        // LedgerPeerDiscovery / SystemDnsResolver / the FullNodeMain resolver chain. Set here,
        // while
        // parsing argv, so they take effect before those classes load (equivalent to -D on the
        // JVM).
        case "--dns-resolver-threads" -> setPropertyOnce("bean.dns.resolver.threads", args[++i]);
        case "--dns-timeout-ms" -> setPropertyOnce("bean.dns.lookup.timeout.ms", args[++i]);
        case "--dns-nonblocking" -> setPropertyOnce("bean.dns.nonblocking", "true");
        case "--db-dir" -> dbDir = Path.of(args[++i]);
        case "--leios" -> leios = true;
        case "--peras" -> peras = true;
        case "--leios-produce" -> {
          leiosProduce = true;
          leiosSubSwitches.add("--leios-produce");
        }
        case "--leios-wire" -> {
          leiosWire = LeiosWire.valueOf(args[++i].trim().toUpperCase());
          // `none` is the flag-off wire itself (what every non-Leios launcher and boot harness
          // passes), so it asks for nothing the flag gates.
          if (leiosWire != LeiosWire.NONE) {
            leiosSubSwitches.add("--leios-wire " + args[i].trim());
          }
        }
        case "--abandon-equal-height-fork" -> abandonEqualHeightFork = true;
        case "--churn-interval-seconds" -> churnIntervalSeconds = Integer.parseInt(args[++i]);
        case "--leios-header-mode" -> {
          leiosHeaderMode = com.zw3rk.bean.consensus.LeiosHeaderMode.parse(args[++i]);
          leiosSubSwitches.add("--leios-header-mode " + args[i].trim());
        }
        // #167 legacy alias: --leios-header-v2 == --leios-header-mode v2.
        case "--leios-header-v2" -> {
          leiosHeaderMode = com.zw3rk.bean.consensus.LeiosHeaderMode.V2;
          leiosSubSwitches.add("--leios-header-v2");
        }
        case "--tip-sink-api-key" -> tipSinkApiKey = args[++i];
        case "--tip-sink-node-id" -> tipSinkNodeId = args[++i];
        case "--tip-sink-platform" -> tipSinkPlatform = args[++i];
        case "--mithril-sign" -> mithrilSign = true;
        case "--mithril-aggregator" -> mithrilAggregator = args[++i];
        case "--mithril-party-id" -> mithrilPartyId = args[++i];
        case "--mempool-capacity-bytes" ->
            mempoolCapacityBytes =
                requireRange(
                    "--mempool-capacity-bytes", Long.parseLong(args[++i]), 1L, Long.MAX_VALUE);
        case "--leios-min-offer-lead" -> {
          leiosMinOfferLead =
              requireRange("--leios-min-offer-lead", Long.parseLong(args[++i]), 0L, Long.MAX_VALUE);
          leiosSubSwitches.add("--leios-min-offer-lead " + args[i].trim());
        }
        case "--node-config" -> nodeConfigFile = Path.of(args[++i]);
        case "--txsub-logic" -> {
          txSubmissionLogic = args[++i];
          // fail at boot on a typo, not at the first inbound session
          com.zw3rk.bean.network.protocols.txsubmission2.TxSubmissionLogicVersion.parse(
              txSubmissionLogic);
        }
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    // A-MED-20: range-validate every numeric knob ONCE, after argv, so a nonsensical value from
    // EITHER source (the BEAN_* env default or its CLI override) fails at boot rather than silently
    // selecting a degenerate branch (surface off / a follow that requests nothing) far from the
    // flag that set it. 0 stays legal where it is the documented "off" value of an *env* default;
    // parsePortFlag above rejects it for an explicitly written port flag.
    requireRange("--metrics-port/BEAN_METRICS_PORT", metricsPort, 0, 65_535);
    requireRange("--listen", listenPort, 0, 65_535);
    requireRange(
        "--follow-pipeline-depth/BEAN_FOLLOW_PIPELINE_DEPTH", followPipelineDepth, 1, 1_024);
    requireRange("--ledger-peers", ledgerPeerTarget, 0, 10_000);
    requireRange(
        "--ledger-peer-min-distinct/BEAN_LEDGER_PEER_MIN_DISTINCT",
        ledgerPeerMinDistinct,
        0,
        10_000);
    requireRange(
        "--churn-interval-seconds/BEAN_CHURN_INTERVAL_SECONDS", churnIntervalSeconds, 0, 86_400);
    requireRange(
        "--forge-max-slots-behind/BEAN_FORGE_MAX_SLOTS_BEHIND",
        forgeMaxSlotsBehind,
        0L,
        1_000_000L);
    requireRange(
        "--forge-veto-stale-p-bound/BEAN_FORGE_VETO_STALE_P_BOUND",
        forgeVetoStalePBound,
        0.0,
        1.0,
        false,
        false);
    requireRange("--forge-late-spin-ms/BEAN_FORGE_LATE_SPIN_MS", forgeLateSpinMillis, 0L, 60_000L);
    requireRange(
        "--forge-spin-pre-boundary-ms/BEAN_FORGE_SPIN_PRE_BOUNDARY_MS",
        forgeSpinPreBoundaryMillis,
        0L,
        1_000L);
    requireRange(
        "--relay-health-timeout-seconds/BEAN_RELAY_HEALTH_TIMEOUT_SECONDS",
        relayHealthTimeoutSeconds,
        1L,
        86_400L);
    // LF1: the Leios gate, after argv so it judges the final command line. A sub-switch without the
    // flag stops the boot by name; the flag on a public magic stops it unless overridden.
    for (String property : LEIOS_ONLY_PROPERTIES) {
      if (System.getProperty(property) != null) {
        leiosSubSwitches.add("-D" + property);
      }
    }
    requireLeiosForSubSwitches(leios, leiosSubSwitches);
    if (leiosWire == null) {
      // LF1 (gate G3): no Leios wire without the flag — no eb-txs store, no Leios sinks.
      leiosWire = leios ? LeiosWire.CIP : LeiosWire.NONE;
    }
    if (leios) {
      // Peerless --leios on a custom label resolves the gate magic from the genesis, mirroring
      // BootConfigStage (a --target peerless:<magic> spec takes the fromSpec path instead).
      NetworkTarget leiosTarget =
          targetSpec != null
              ? NetworkTarget.fromSpec(targetSpec)
              : resolveLeiosGateTarget(network, shelleyGenesis);
      refuseLeiosOnPublicNetwork(
          leiosTarget.magic(), isEnvTrue(env.get(ALLOW_PUBLIC_NETWORK_LEIOS_ENV)));
    }
    // Peras gate, judged on the final command line: the enforce property resolves against the
    // final --peras verdict (default true with it on), and refuses when set without it.
    boolean perasCertEnforce =
        resolvePerasCertEnforce(peras, System.getProperty(PERAS_CERT_ENFORCE_PROPERTY));
    LOG.log(leios ? System.Logger.Level.WARNING : System.Logger.Level.INFO, leiosBanner(leios));
    LOG.log(
        peras ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        perasBanner(peras, perasCertEnforce));
    LOG.log(System.Logger.Level.INFO, followPipelineDepthBanner(followPipelineDepth));
    return new NodeConfig(
        network,
        socket,
        snapshotState,
        shelleyGenesis,
        leadershipIcal,
        enforceValidation,
        peers,
        ledgerPeerTarget,
        insecureSnapshot,
        ancillaryVkey,
        producerMode,
        allowDebugEpochState,
        poolKeysDirs,
        producerProtocolMajor,
        listenPort,
        metricsPort,
        metricsBind,
        peersExpose,
        targetSpec,
        admissionMode,
        forgeSpinToBoundary,
        forgeSpinPreBoundaryMillis,
        historyRetention,
        immutableChunk,
        forgeVetoMode,
        forgeMaxSlotsBehind,
        forgeMaxSlotsBehindSet,
        forgeVetoStalePBound,
        forgeLateSpinMillis,
        aheadForkVetoMode,
        noDeliveryVetoMode,
        noDeliveryVetoWindowMillis,
        followPipelineDepth,
        peerGovernorMode,
        peerSharingDiscovery,
        warmPool,
        peerRank,
        inboundForwarded,
        expectProxyHeader,
        relays,
        relayAuthSkey,
        relayAuthCert,
        relayHealth,
        relayHealthTimeoutSeconds,
        dbDir,
        leios,
        leiosProduce,
        leiosWire,
        abandonEqualHeightFork,
        churnIntervalSeconds,
        ledgerPeerMinDistinct,
        leiosHeaderMode,
        tipSinkApiKey,
        tipSinkNodeId,
        tipSinkPlatform,
        mithrilSign,
        mithrilAggregator,
        mithrilPartyId,
        mempoolCapacityBytes,
        leiosMinOfferLead,
        nodeConfigFile,
        txSubmissionLogic,
        peras,
        perasCertEnforce);
  }

  /**
   * Resolve the --leios gate target: the named network's relay, or — for a custom label — a
   * magic-only peerless target whose magic is read from the shelley genesis beside the boot. An
   * unreadable genesis (or none) rethrows the unknown-network refusal; the real genesis error
   * surfaces later in {@code BootConfigStage}.
   */
  private static NetworkTarget resolveLeiosGateTarget(String network, Path shelleyGenesisFile) {
    try {
      return NetworkTarget.resolve(network);
    } catch (IllegalArgumentException unknown) {
      if (shelleyGenesisFile != null) {
        try {
          long magic = ShelleyGenesis.parse(Files.readString(shelleyGenesisFile)).networkMagic();
          return NetworkTarget.peerless(magic);
        } catch (Exception unreadable) {
          // Fall through to the unknown-network refusal below.
        }
      }
      throw unknown;
    }
  }

  /** Whether an env-var value is set to a truthy token (1 / true / yes, case-insensitive). */
  static boolean isEnvTrue(String value) {
    return value != null
        && (value.equals("1") || value.equalsIgnoreCase("true") || value.equalsIgnoreCase("yes"));
  }

  /** A "0"/"false"/"no" env value — the explicit kill-switch for a default-on flag. */
  static boolean isEnvFalse(String value) {
    return value != null
        && (value.equals("0") || value.equalsIgnoreCase("false") || value.equalsIgnoreCase("no"));
  }

  /**
   * A4 (de-static plan): the {@code --dns-*} cases below write a system property so
   * LedgerPeerDiscovery/SystemDnsResolver — which read it into a {@code static final} at class load
   * — pick it up. That only works because {@code parse()} happens to run first; an undocumented
   * load-order dependency that used to silently no-op on a second {@code parse()} in the same JVM
   * (a test harness, or a future multi-network composition root calling {@code parse()} more than
   * once): the classes were already loaded, the statics already frozen, and the new value was
   * accepted here yet had zero effect. A repeated call with the SAME value is a harmless idempotent
   * re-parse; a DIFFERENT value is a genuine misconfiguration and must fail loudly instead of being
   * silently ignored.
   */
  private static void setPropertyOnce(String key, String value) {
    String existing = System.getProperty(key);
    if (existing != null && !existing.equals(value)) {
      throw new IllegalArgumentException(
          "system property "
              + key
              + " is already set to \""
              + existing
              + "\" — cannot also set it to \""
              + value
              + "\" (parse() was called twice with conflicting --dns-* flags in this JVM)");
    }
    System.setProperty(key, value);
  }

  /**
   * Parse an integer env value, falling back to {@code dflt} when unset/blank. A <b>malformed</b>
   * value FAILS LOUDLY (A-MED-20) — it used to be swallowed to {@code dflt} with no log and no
   * throw, while the identical CLI flag threw from {@code Integer.parseInt}. That silence degraded
   * the node invisibly: a {@code BEAN_METRICS_PORT} of {@code "9100/tcp"} or an unexpanded {@code
   * ${PORT}} yielded 0, so {@code LiveMetrics}/{@code MetricsServer}/the summary loop were never
   * constructed and <em>no line said so</em> (the confirmation printf sits inside the {@code if}) —
   * a Prometheus scraper just saw a down target on a live block producer. Same silence applied to
   * the pipeline depth, ledger-peer floor, churn interval and forge-slots-behind knobs. This now
   * matches the policy {@link AdmissionMode#parse} already documents for this file: fail loudly
   * rather than silently run the wrong configuration.
   *
   * @param name the variable name for the failure message (e.g. {@code "BEAN_METRICS_PORT"})
   */
  static int parseIntEnv(String name, String value, int dflt) {
    if (value == null || value.isBlank()) {
      return dflt;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          name
              + ": expected an integer, got \""
              + value
              + "\" — failing loudly rather than silently running the default ("
              + dflt
              + ")",
          e);
    }
  }

  /**
   * Split a comma-separated list flag into its non-blank, trimmed entries — the {@code --pool-keys}
   * pattern, now applied to every comma-list flag (A-HIGH-15).
   *
   * <p>An <b>all-blank</b> value is <b>rejected loudly</b> rather than normalised to an empty list,
   * because both silent readings re-route a live node. {@code List.of("".split(","))} is a
   * ONE-element list holding {@code ""}, so {@code peers.isEmpty()} was <em>false</em>: the node
   * took the multi-peer path with a single undialable peer, installed {@code LiveEpochNonce} as its
   * η source, never adopted, and therefore forged <em>nothing, forever, with no error</em> — on an
   * invocation that would have forged normally on the single-peer path. Normalising to empty is no
   * better: it would silently pick the single-peer path, or silently disarm the {@code
   * --relay-health} startup gate. The realistic trigger is {@code --peers "$PEERS"} with an unset
   * variable in a supervisor script, so the only reading that cannot mis-route a producer in
   * silence is to fail at parse time — the same policy as {@link AdmissionMode#parse} and the
   * unknown-argument default in {@link #parse}. An operator who wants the surface off omits the
   * flag.
   */
  static List<String> parseCommaList(String flag, String raw) {
    List<String> entries = new ArrayList<>();
    for (String part : raw.split(",")) {
      if (!part.isBlank()) {
        entries.add(part.trim());
      }
    }
    if (entries.isEmpty()) {
      throw new IllegalArgumentException(
          flag
              + ": no entry in \""
              + raw
              + "\" — a blank list is rejected rather than silently changing the node's"
              + " follow/diffusion path (omit "
              + flag
              + " to leave it unset)");
    }
    return List.copyOf(entries);
  }

  /**
   * Parse a TCP-port CLI flag: {@code 1…65535}, so {@code --listen 0} FAILS rather than silently
   * selecting the "off" branch (A-MED-20 — at 0 the inbound {@code RelayServer} is never
   * constructed and every forged block orphans). Omitting the flag is how an operator turns the
   * surface off; writing the flag means they want the port.
   */
  static int parsePortFlag(String flag, String raw) {
    int port;
    try {
      port = Integer.parseInt(raw.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          flag + ": expected a TCP port 1…65535, got \"" + raw + "\"", e);
    }
    return requireRange(flag, port, 1, 65_535);
  }

  /**
   * Range-validate a numeric knob, failing loudly outside {@code [min,max]} (A-MED-20). Without
   * this a negative or nonsensical value silently selected a degenerate branch (port 0 ⇒ surface
   * off, depth 0 ⇒ a follow that requests nothing) far from the flag that set it.
   */
  static int requireRange(String name, int value, int min, int max) {
    if (value < min || value > max) {
      throw new IllegalArgumentException(name + ": expected " + min + "…" + max + ", got " + value);
    }
    return value;
  }

  /** {@link #requireRange(String, int, int, int)} for the {@code long}-valued knobs. */
  static long requireRange(String name, long value, long min, long max) {
    if (value < min || value > max) {
      throw new IllegalArgumentException(name + ": expected " + min + "…" + max + ", got " + value);
    }
    return value;
  }

  /**
   * {@link #requireRange(String, int, int, int)} for a {@code double}-valued knob, with explicit
   * endpoint control: a probability bound must lie strictly inside (0,1) — 0 would veto every
   * idle slot, 1 would veto none via the lag axis and silently disable the rule.
   */
  static double requireRange(
      String name, double value, double min, double max, boolean minInclusive, boolean maxInclusive) {
    boolean lowOk = minInclusive ? value >= min : value > min;
    boolean highOk = maxInclusive ? value <= max : value < max;
    if (!(lowOk && highOk)) {
      throw new IllegalArgumentException(
          name + ": expected " + (minInclusive ? "[" : "(") + min + "…" + max
              + (maxInclusive ? "]" : ")") + ", got " + value);
    }
    return value;
  }

  /**
   * As {@link #parseIntEnv}, for a {@code double}-valued knob. Fails loudly on a non-numeric
   * value rather than silently running the default.
   */
  static double parseDoubleEnv(String name, String value, double dflt) {
    String v = trimToNull(value);
    if (v == null) {
      return dflt;
    }
    try {
      return Double.parseDouble(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          name + ": expected a number, got \"" + value
              + "\" — failing loudly rather than silently running the default (" + dflt + ")",
          e);
    }
  }

  /** Trim an env value; {@code null}/blank becomes {@code null} (the "unset" sentinel). */
  static String trimToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  /** As {@link #trimToNull}, but {@code null}/blank falls back to {@code dflt} instead of null. */
  static String trimToNullOr(String value, String dflt) {
    String v = trimToNull(value);
    return v == null ? dflt : v;
  }
}
