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
package com.zw3rk.bean.node.cli;

import static com.zw3rk.bean.node.cli.CliFlag.of;

import java.util.List;

/**
 * The flag registry of {@code FullNodeMain}: one entry per switch {@code NodeConfig.parse}
 * accepts. {@code NodeConfig.parse} keeps its own typed {@code switch} (byte-identical parsing);
 * {@code NodeFlagRegistryTest} fails when the two drift apart, so an undocumented flag cannot be
 * added and a documented flag cannot be removed from the parser unnoticed. The man page and
 * {@code --help} are generated from this list.
 */
public final class NodeFlags {
  private NodeFlags() {}

  public static final String NETWORK = "NETWORK";
  public static final String PEERS = "PEERS";
  public static final String STORAGE = "STORAGE";
  public static final String PRODUCER = "PRODUCER";
  public static final String MITHRIL = "MITHRIL";
  public static final String LEIOS = "LEIOS";
  public static final String OBSERVABILITY = "OBSERVABILITY";

  public static final List<String> SECTIONS =
      List.of(NETWORK, PEERS, STORAGE, PRODUCER, MITHRIL, LEIOS, OBSERVABILITY);

  public static final List<CliFlag> FLAGS =
      List.of(
          // NETWORK
          of(NETWORK, "--network", "NAME", "preview",
              "The network to follow: mainnet, preprod, preview, or the label of a devnet. It"
                  + " selects the era configuration and the default state directory"
                  + " (db/NAME)."),
          of(NETWORK, "--target", "HOST:PORT:MAGIC", "the named network's relay",
              "Follow this relay instead of the named network's one, for a specific relay or a"
                  + " local devnet such as 127.0.0.1:3001:42. The form peerless:MAGIC names no"
                  + " upstream: the node boots with that magic and never dials. --network stays"
                  + " the label. Without --snapshot a devnet target is follow-only."),
          of(NETWORK, "--socket", "PATH", "derived from the state directory",
              "The Unix socket on which the node serves node-to-client queries and"
                  + " transaction submission."),
          of(NETWORK, "--listen", "PORT", "0 (off)",
              "Accept inbound node-to-node peers on PORT and serve each our selected chain, so"
                  + " the network can sync forged blocks by dialling this node. Pair it with a"
                  + " public forward when the node is behind NAT. 0 means outbound-only."),
          of(NETWORK, "--shelley-genesis", "FILE", null,
              "The Shelley genesis file. For a snapshot-less testnet it seeds the UTxO from"
                  + " initialFunds and follows from genesis; it is ignored when --snapshot is"
                  + " given. The config.json next to it is the default for --node-config."),
          of(NETWORK, "--node-config", "FILE", "config.json next to --shelley-genesis",
              "The network's published node configuration, read for the node settings bean"
                  + " honours (TxSubmissionLogicVersion, TxSubmissionInitDelay, EgressBudgetMbps,"
                  + " LeiosAdaptiveEndorsements). The system property cardano.bean.nodeConfig is"
                  + " the fallback."),
          of(NETWORK, "--txsub-logic", "v1|v2", "from the node configuration",
              "Override the node configuration's TxSubmissionLogicVersion for inbound"
                  + " transaction submission. TxSubmissionLogicV1 and TxSubmissionLogicV2 are"
                  + " accepted too. A typo stops the boot."),
          of(NETWORK, "--admission-mode", "strict|lenient", "strict",
              "How the mempool disposes of an invalid transaction. strict drops it; lenient"
                  + " surfaces it, including malformed ones, to a passive observer. Neither mode"
                  + " lets an invalid transaction reach the forge or diffusion set.")
              .env("BEAN_ADMISSION_MODE"),
          of(NETWORK, "--mempool-capacity-bytes", "N", "not given",
              "The mempool byte budget, exactly N bytes (N >= 1). When absent the older"
                  + " cardano.bean.mempool.bytes applies, else the stock node's default (twice the"
                  + " block's transaction capacity), else the Leios sizing on a --leios node."),
          of(NETWORK, "--follow-pipeline-depth", "N", "16",
              "Pipelined ChainSync window per peer, 1 to 1024. 16 keeps up to 16 requests in"
                  + " flight so a header backlog drains in about one round trip. 1 is the backup:"
                  + " the legacy synchronous loop.")
              .env("BEAN_FOLLOW_PIPELINE_DEPTH"),
          of(NETWORK, "--expect-proxy-header", null, "off",
              "Read the HAProxy PROXY v1/v2 header on inbound connections so the peer label is"
                  + " the real client address.")
              .env("BEAN_EXPECT_PROXY_HEADER"),
          of(NETWORK, "--inbound-forwarded", null, "off",
              "Inbound peers arrive behind a forwarder (WireGuard, SSH) that collapses every"
                  + " remote peer to one source address. Waive the per-address eclipse cap that"
                  + " would otherwise throttle all of them."),
          of(NETWORK, "--enforce-validation", null, "on",
              "Reject a followed header or block that bean's own validation rejects (the"
                  + " default since 2026-06-23). BEAN_ENFORCE_VALIDATION=0 turns the default off.")
              .env("BEAN_ENFORCE_VALIDATION"),
          of(NETWORK, "--no-enforce-validation", null, null,
              "Monitor mode: log the divergence instead of rejecting. The kill-switch for"
                  + " --enforce-validation.")
              .alias("--monitor"),
          of(NETWORK, "--enforce-from-genesis", null, "off",
              "Arm the from-genesis (snapshot-less) phase-1 block validator in ENFORCE mode"
                  + " instead of the default MONITOR, so a followed block bean's phase-1 rejects"
                  + " is refused rather than logged. For testing an invalid block or a modified"
                  + " minFeeA from genesis. The --monitor kill-switch still disarms it."),
          // PEERS
          of(PEERS, "--peers", "HOST:PORT,...", "none",
              "Follow several peers and run bean's own Praos fork choice across their candidate"
                  + " chains instead of trusting one peer. Requires --snapshot or"
                  + " --shelley-genesis (from-genesis seeds the validators from the nonce fold)."
                  + " Each peer connection also diffuses the node's chain."),
          of(PEERS, "--ledger-peers", "N", "0 (off)",
              "Curate the follow set from the ledger: the --peers roots plus N stake-weighted,"
                  + " DNS-resolved relays of ledger pools. Requires --snapshot. Range 0 to"
                  + " 10000."),
          of(PEERS, "--ledger-peer-min-distinct", "N", "0 (off)",
              "Floor the ledger fill at N distinct upstreams even when stake weighting would"
                  + " collapse the sample to one hub. Range 0 to 10000.")
              .env("BEAN_LEDGER_PEER_MIN_DISTINCT"),
          of(PEERS, "--peer-governor", "off|shadow", "off",
              "Peer-selection governor rollout. off leaves the live curation as the only"
                  + " authority; shadow computes and logs the governor's would-be decision each"
                  + " reconcile without changing the followed set. flag and enforce are reserved"
                  + " and rejected.")
              .env("BEAN_PEER_GOVERNOR"),
          of(PEERS, "--peer-rank", "adoption|tip-delivery", "adoption",
              "How followed peers are ranked and evicted. tip-delivery keeps the fastest tip"
                  + " deliverers and evicts slow ones. It never touches chain adoption and only"
                  + " matters with --ledger-peers.")
              .env("BEAN_PEER_RANK"),
          of(PEERS, "--peer-sharing-discovery", null, "off",
              "Ask established peers for the peers they know and blend the routable results into"
                  + " the follow set. Only meaningful with --ledger-peers."),
          of(PEERS, "--warm-pool", null, "off",
              "Split the follow set into warm and hot peers: oversample the ledger peers to"
                  + " about 1.5 times and promote only the best to consuming hot peers. The rest"
                  + " stay connected and diffusing.")
              .env("BEAN_WARM_POOL"),
          of(PEERS, "--churn-interval-seconds", "N", "3300",
              "The base gap between proactive follow-set churns, 0 to 86400. The follow set is"
                  + " sticky between churns. 0 restores the legacy fast churn of 25 percent every"
                  + " reconcile.")
              .env("BEAN_CHURN_INTERVAL_SECONDS"),
          of(PEERS, "--dns-resolver-threads", "N", null,
              "Size of the DNS resolver pool. Sets the system property"
                  + " bean.dns.resolver.threads before the resolver classes load."),
          of(PEERS, "--dns-timeout-ms", "MS", null,
              "DNS lookup timeout. Sets the system property bean.dns.lookup.timeout.ms."),
          of(PEERS, "--dns-nonblocking", null, "off",
              "Use the non-blocking DNS resolver. Sets the system property"
                  + " bean.dns.nonblocking=true."),
          // STORAGE
          of(STORAGE, "--db-dir", "PATH", "db/NETWORK",
              "The per-node state directory: chain database, off-heap UTxO base, LSM overlay,"
                  + " derived node-to-client socket and dumps. Lets several instances share a"
                  + " host."),
          of(STORAGE, "--snapshot", "FILE", null,
              "A Conway ledger snapshot state file. It supplies real protocol parameters over"
                  + " node-to-client and seeds the header validators, the UTxO and the producer's"
                  + " eta and sigma. Public networks verify the Mithril certificate chain first;"
                  + " see --insecure-snapshot."),
          of(STORAGE, "--history-retention", "WINDOW", "archival (keep everything)",
              "Bound the on-disk block store by deleting settled segments older than WINDOW:"
                  + " months, days, hours, epochs or slots (for example 6months), or none. The"
                  + " window is relative to the frontier and rounded up to a chunk boundary. Any"
                  + " value but none turns on TRUST ledger checkpoints"
                  + " (cardano.bean.ledger.checkpoint and .trust) unless they are set."),
          of(STORAGE, "--immutable-chunk", "SIZE", "512MB, also broken at epoch boundaries",
              "The block-store segment size: 512MB, 1GB, 1epoch, Nslots or Nh."),
          // PRODUCER
          of(PRODUCER, "--producer", null, "off",
              "Forge blocks as a stake pool on the validated tip, using the live eta and the"
                  + " pool's live sigma. Loads keys from --pool-keys. Requires --snapshot."),
          of(PRODUCER, "--allow-debug-epoch-state", null, "off",
              "Serve GetCBOR(DebugEpochState) (tag 8) even when running as a producer. A"
                  + " producer refuses tag 8 by default: the gather holds the ledger tracker"
                  + " lock for its whole duration and stalls block application. Pass this flag"
                  + " only to take that stall deliberately (never on a block-producing mainnet"
                  + " node)."),
          of(PRODUCER, "--pool-keys", "DIR[,DIR...]", "wallet/NETWORK",
              "Key directories, one per pool, comma-separated or the flag repeated. All pools"
                  + " share the chain database and follow, each with its own sigma, VRF key and"
                  + " operational certificate."),
          of(PRODUCER, "--protocol-major", "N", "the forge default",
              "The protocol major version to forge at; it must equal the network's enacted"
                  + " major. A Dijkstra major (or above) counts as a Leios sub-switch."),
          of(PRODUCER, "--leadership-ical", "FILE", "off",
              "Write our pools' leadership schedule for the upcoming epoch to an iCalendar file,"
                  + " refreshed each epoch. Requires --producer and --ledger-peers."),
          of(PRODUCER, "--relay", "HOST:PORT,...", "none",
              "Relays the producer dials out to and serves its chain over (topology for a"
                  + " producer behind NAT). Authenticate with --relay-auth-skey and"
                  + " --relay-auth-cert."),
          of(PRODUCER, "--relay-auth-skey", "FILE", null,
              "File holding the hex relay-auth secret minted offline by RelayAuthKeygen."),
          of(PRODUCER, "--relay-auth-cert", "FILE", null,
              "File holding the cold-signed relay-auth certificate minted offline by"
                  + " RelayAuthKeygen."),
          of(PRODUCER, "--relay-health", "HOST:PORT,...", "none",
              "Public fan-out endpoints (a relay's public listen ports, distinct from --relay's"
                  + " dial-in ports) that must prove they carry this producer's tip before it is"
                  + " allowed to forge."),
          of(PRODUCER, "--relay-health-timeout-seconds", "N", "90",
              "How long the --relay-health endpoints get to prove they carry the tip.")
              .env("BEAN_RELAY_HEALTH_TIMEOUT_SECONDS"),
          of(PRODUCER, "--forge-spin-to-boundary", null, "off",
              "Sleep to --forge-spin-pre-boundary-ms before a slot boundary, then busy-spin the"
                  + " remainder for a precise wakeup. Costs a little CPU per pool per slot.")
              .env("BEAN_FORGE_SPIN_TO_BOUNDARY"),
          of(PRODUCER, "--forge-spin-pre-boundary-ms", "MS", "15",
              "The pre-boundary window of --forge-spin-to-boundary. It must exceed the OS sleep"
                  + " overshoot (about 12 ms on macOS) or the spin never engages.")
              .env("BEAN_FORGE_SPIN_PRE_BOUNDARY_MS"),
          of(PRODUCER, "--forge-veto", "off|monitor|enforce", "off",
              "The event-driven forge veto. monitor logs its forge-or-skip decision per led slot"
                  + " but forges anyway; enforce waits briefly for a fresh tip, then forges late"
                  + " or skips the slot that would be born an orphan.")
              .env("BEAN_FORGE_VETO"),
          of(PRODUCER, "--forge-veto-ahead-fork", "off|monitor|enforce", "off",
              "An independent veto for a producer ahead of the network on a private fork."
                  + " Separate from --forge-veto because that flag's legacy skips are active in"
                  + " off.")
              .env("BEAN_FORGE_VETO_AHEAD_FORK"),
          of(PRODUCER, "--forge-no-delivery-veto", "off|monitor|enforce", "off",
              "An independent veto that skips a leader slot once no network-delivered block"
                  + " has landed for --forge-no-delivery-window-ms. monitor logs the"
                  + " would-suppress decision but forges anyway.")
              .env("BEAN_FORGE_NO_DELIVERY_VETO"),
          of(PRODUCER, "--forge-no-delivery-window-ms", "MS", "300000",
              "No network-delivered block for this long suppresses a leader slot under"
                  + " --forge-no-delivery-veto (about 15 expected blocks at f=0.05).")
              .env("BEAN_FORGE_NO_DELIVERY_WINDOW_MS"),
          of(PRODUCER, "--forge-max-slots-behind", "K", "45",
              "Explicit stale-tip lag threshold: a tip more than K slots behind wall-clock is"
                  + " veto-eligible. Only takes effect when explicitly set; otherwise the"
                  + " threshold is derived from the chain's active-slot coefficient and"
                  + " --forge-veto-stale-p-bound. Range 0 to 1000000.")
              .env("BEAN_FORGE_MAX_SLOTS_BEHIND"),
          of(PRODUCER, "--forge-veto-stale-p-bound", "P", "1e-4",
              "Veto-eligibility probability bound: a tip L slots behind wall-clock is"
                  + " veto-eligible only when P(no block in L slots) = (1-f)^L falls below P,"
                  + " with f the chain's active-slot coefficient from genesis (f=0.05 gives a"
                  + " 180-slot threshold). Must lie strictly inside (0,1).")
              .env("BEAN_FORGE_VETO_STALE_P_BOUND"),
          of(PRODUCER, "--forge-late-spin-ms", "MS", "2000",
              "Milliseconds past the leader slot to wait for a fresh tip before skipping.")
              .env("BEAN_FORGE_LATE_SPIN_MS"),
          of(PRODUCER, "--abandon-equal-height-fork", null, "off",
              "Force the equal-height self-abandon on for a producer that owns a --relay: at"
                  + " equal height abandon the private fork for the network branch. Enabled on"
                  + " the Leios test network only; preview and preprod keep the strict VRF"
                  + " tiebreak.")
              .env("BEAN_ABANDON_EQUAL_HEIGHT_FORK"),
          // MITHRIL
          of(MITHRIL, "--insecure-snapshot", null, "off",
              "Skip verification of the snapshot's Mithril ancillary signature, certificate"
                  + " chain, beacon binding and digests. For devnets and hand-built snapshots"
                  + " only. A public-network producer also needs"
                  + " BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1.")
              .env("BEAN_INSECURE_SNAPSHOT"),
          of(MITHRIL, "--mithril-ancillary-vkey", "FILE", null,
              "The verification key file for the snapshot's Mithril ancillary signature."),
          of(MITHRIL, "--mithril-sign", null, "off",
              "Run the in-JVM Mithril signer: register the pool's per-epoch BLS key and sign"
                  + " CardanoDatabase beacons, reusing the forge KES key. A signer error never"
                  + " disturbs forging or following. Requires --pool-keys.")
              .env("BEAN_MITHRIL_SIGN"),
          of(MITHRIL, "--mithril-aggregator", "URL", null,
              "Aggregator base URL for the signer, for example the release-preprod or"
                  + " release-mainnet aggregator.")
              .env("BEAN_MITHRIL_AGGREGATOR"),
          of(MITHRIL, "--mithril-party-id", "POOL_ID", null,
              "The pool's registered bech32 pool1... identifier, used as the signer party id.")
              .env("BEAN_MITHRIL_PARTY_ID"),
          of(MITHRIL, "--mithril-mode", "sigma-only|full|additive",
              "auto (full on archival [0, N] nodes, sigma-only on snapshot-booted/pruned ones)",
              "Which signed entity types the signer attempts. sigma-only signs"
                  + " MithrilStakeDistribution + CardanoStakeDistribution from live sigma only;"
                  + " full signs all four entity types from genesis; additive (explicit opt-in for"
                  + " pruned nodes) chains CardanoTransactions and CardanoDatabase v2 off certified"
                  + " Merkle frontiers. Per-entity -Dcardano.bean.mithril.<entity>.mode flags"
                  + " override the mode's default for that entity.")
              .env("BEAN_MITHRIL_MODE"),
          // LEIOS
          of(LEIOS, "--leios", null, "off",
              "Enable the Dijkstra era and the Leios prototype together. Off means a Conway node."
                  + " Every other Leios flag needs it and the boot refuses them without it.")
              .env("BEAN_LEIOS"),
          of(LEIOS, "--leios-produce", null, "off",
              "Produce endorser blocks, serve and diffuse them, cast committee votes, aggregate"
                  + " a certificate and embed it in the ranking block. Needs --producer.")
              .env("BEAN_LEIOS_PRODUCE"),
          of(LEIOS, "--leios-wire", "none|cip|demo", "none; cip with --leios",
              "Which Leios wire to open on a link. none opens no Leios mini-protocols; cip uses"
                  + " the CIP-0164 protocol ids; demo is the prototype's two-protocol wire. cip"
                  + " and demo both use mux ids 18 and 19 and exclude each other on one link."),
          of(LEIOS, "--leios-header-mode", "auto|v1|v2", "auto",
              "Which Leios header body a producer forges. auto detects the network's format from"
                  + " the headers it adopts and stays on the 10-field form until the network moves"
                  + " to the 12-field one. v1 and v2 force the form.")
              .env("BEAN_LEIOS_HEADER_MODE"),
          of(LEIOS, "--leios-header-v2", null, "off",
              "Legacy spelling of --leios-header-mode v2.")
              .env("BEAN_LEIOS_HEADER_V2")
              .asDeprecated(),
          of(LEIOS, "--leios-min-offer-lead", "SLOTS", "3600",
              "An endorser block is offered to a LeiosNotify subscriber only while its slot is"
                  + " at least SLOTS above this node's immutable tip (upstream's"
                  + " LeiosMinOfferLead). A short-horizon test network sets its own."),
          // OBSERVABILITY
          of(OBSERVABILITY, "--metrics-port", "PORT", "0 (off)",
              "Serve /metrics (Prometheus text: propagation and adoption distributions, resource"
                  + " gauges) on PORT and print a periodic summary line.")
              .env("BEAN_METRICS_PORT"),
          of(OBSERVABILITY, "--metrics-bind", "ADDR", "loopback only",
              "The interface the /metrics server binds. The endpoint is unauthenticated, so the"
                  + " default is loopback; name a private interface or 0.0.0.0 to expose it"
                  + " off-box.")
              .env("BEAN_METRICS_BIND"),
          of(OBSERVABILITY, "--peers-expose", null, "off",
              "Also publish the /peers topology JSON on an off-box metrics bind. Separate from"
                  + " --metrics-bind so moving /metrics does not publish the peer graph.")
              .env("BEAN_PEERS_EXPOSE"),
          of(OBSERVABILITY, "--plutus-trace-failures", null, "off",
              "Debug: append a failed Plutus script's trace messages to its phase-2 failure"
                  + " explanation (mempool rejection detail, diagnostics). The script is re-run"
                  + " once with a trace log; the verdict is unchanged. Sets the system property"
                  + " cardano.bean.plutus.traceFailures=true."),
          of(OBSERVABILITY, "--tip-sink-api-key", "KEY", null,
              "Credential handed to an optional, separately distributed tip-event sink. Absent"
                  + " means reporting stays fully off. Prefer the environment variable: argv is"
                  + " visible to every local user. Takes effect together with --producer.")
              .env("BEAN_TIP_SINK_API_KEY"),
          of(OBSERVABILITY, "--tip-sink-node-id", "ID", null,
              "Optional node identifier handed to the tip-event sink.")
              .env("BEAN_TIP_SINK_NODE_ID"),
          of(OBSERVABILITY, "--tip-sink-platform", "NAME", "bean",
              "Platform label handed to the tip-event sink.")
              .env("BEAN_TIP_SINK_PLATFORM"));
}
