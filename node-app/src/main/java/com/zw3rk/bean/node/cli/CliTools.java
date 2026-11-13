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

/** Every command that has a generated man page. */
public final class CliTools {
  private CliTools() {}

  /** FullNodeMain, installed as bean-node. */
  public static final CliTool NODE =
      new CliTool(
          "bean-node",
          "com.zw3rk.bean.node.FullNodeMain",
          "run a Cardano node: follow, validate, serve and optionally forge",
          "bean-node is the Bean Cardano node. It follows a network over node-to-node,"
              + " validates every header and block with its own consensus and ledger, stores the"
              + " chain, and serves node-to-client queries and node-to-node peers. With --producer"
              + " it forges blocks as a stake pool.\n\n"
              + "Every option below can also be preset by the environment variable shown with it;"
              + " a flag on the command line overrides the variable. An unknown argument stops the"
              + " boot. Run with the single argument --help to print the option list. System"
              + " properties (-D) tune lower-level behaviour and are listed at the end.",
          NodeFlags.SECTIONS,
          NodeFlags.FLAGS,
          List.of(
              "db/NETWORK|The default state directory (see --db-dir).",
              "wallet/NETWORK|The default pool key directory (see --pool-keys)."),
          List.of(
              "0|Orderly shutdown.",
              "1|Boot abort: an invalid argument or configuration, or a failure while starting.",
              "70|Fatal node-wide failure (for example a storage failure). The JVM halts so a"
                  + " supervisor restarts the node."),
          List.of(
              "bean-turbo-sync(1)",
              "bean-mithril-store-verify(1)",
              "bean-mithril-history-backfill(1)"),
          true);

  /** TurboChunkSyncMain. */
  public static final CliTool TURBO =
      new CliTool(
          "bean-turbo-sync",
          "com.zw3rk.bean.node.sync.TurboChunkSyncMain",
          "bulk-sync immutable chunks into a chain database",
          "bean-turbo-sync pulls immutable chunk files in parallel from a local directory or an"
              + " HTTP mirror, checks each against the Mithril-certified digest list, seeds the"
              + " Byron genesis UTxO, and validates and stores the chunks with the sharded fold"
              + " and the parallel signature check.\n\n"
              + "It needs a source (--dir or --mirror). It is the chunk-bulk path, not the"
              + " peer-based genesis sync.",
          List.of("SOURCE", "VALIDATION", "OUTPUT"),
          List.of(
              of("SOURCE", "--dir", "DIR", null,
                  "A local cardano-node ImmutableDB chunk directory (a mirror on disk)."),
              of("SOURCE", "--mirror", "URL", null,
                  "An HTTP chunk mirror; chunks are fetched from URL/NNNNN.chunk."),
              of("SOURCE", "--chunks", "N", "every certified chunk",
                  "How many chunks a --mirror run fetches."),
              of("SOURCE", "--pad", "N", "5",
                  "Digits in the chunk file names."),
              of("SOURCE", "--from-chunk", "I", "0",
                  "Resume: start at chunk I."),
              of("SOURCE", "--fetch", "N", "8",
                  "Parallel fetchers, 1 to 64."),
              of("SOURCE", "--max-buffer-mb", "N", "512",
                  "Bytes the chunks in flight may hold, 1 to 4096. A --mirror fetch reserves"
                      + " 256 MiB until its body is known, so a mirror run fetches about N/256"
                      + " chunks at once; raise N and --fetch for speed."),
              of("VALIDATION", "--network", "NAME", "mainnet",
                  "mainnet, preprod or preview: whose certified digest list the chunks are"
                      + " checked against."),
              of("VALIDATION", "--digests-file", "FILE", null,
                  "Read the network's digest list from a file. It is certified all the same."),
              of("VALIDATION", "--digests-url", "URL", "the network's aggregator",
                  "Fetch the digest list from this URL."),
              of("VALIDATION", "--aggregator", "URL", "the network's public aggregator",
                  "The Mithril aggregator that certifies the digest list."),
              of("VALIDATION", "--byron-genesis", "FILE", null,
                  "The network's Byron genesis; its balances start the fold."),
              of("VALIDATION", "--shelley-genesis", "FILE", null,
                  "The network's Shelley genesis; its initialFunds start the fold of a chain"
                      + " that does not start in Byron."),
              of("VALIDATION", "--genesis-hash", "HEX", null,
                  "The network's Byron genesis hash (ByronGenesisHash of the node"
                      + " configuration), 64 hex characters."),
              of("OUTPUT", "--db", "FILE", "turbo.immutabledb",
                  "The ImmutableDb to build. Resumable with --from-chunk."),
              of("OUTPUT", "--fold-checkpoint", "FILE", "DB.fold",
                  "Where the fold's UTxO is kept across runs.")),
          List.of("turbo.immutabledb|The default output database."),
          List.of(
              "0|Done, no validation violation.",
              "1|Chain-link or witness violations were found."),
          List.of("bean-node(1)", "bean-mithril-history-backfill(1)"),
          false);

  /** MithrilStoreVerifyMain. */
  public static final CliTool STORE_VERIFY =
      new CliTool(
          "bean-mithril-store-verify",
          "com.zw3rk.bean.node.mithril.MithrilStoreVerifyMain",
          "check the Mithril digest and transaction-range stores against certified roots",
          "bean-mithril-store-verify compares the Merkle root of cdb-digests.bin and the MMR root"
              + " of ctx-ranges.bin with the roots of chain-verified aggregator certificates."
              + " It prints one verdict line per store and a RESULT line.\n\n"
              + "The stores are copied to a scratch directory and opened there, so nothing in"
              + " --dir is modified and a running node's files are not locked. Per store the"
              + " tool takes the newest listed certificate the store covers, checks its"
              + " certificate chain down to the bundled genesis key, and compares roots.",
          List.of("OPTIONS"),
          List.of(
              of("OPTIONS", "--network", "NAME", "mainnet", "mainnet, preprod or preview."),
              of("OPTIONS", "--dir", "DIR", "required",
                  "The directory holding ctx-ranges.bin (with .ckpt) and cdb-digests.bin (with"
                      + " .crc)."),
              of("OPTIONS", "--aggregator", "URL", "the network's public aggregator",
                  "The aggregator to ask for certificates."),
              of("OPTIONS", "--ctx-certificate", "HASH", null,
                  "Verify against this CardanoTransactions certificate, fetched by hash. This is"
                      + " the only way to verify a CardanoTransactions store: a store settles"
                      + " behind the chain tip, while the aggregator lists only its newest 20"
                      + " certificates."),
              of("OPTIONS", "--cdb-certificate", "HASH", null,
                  "Verify against this CardanoDatabase certificate, fetched by hash.")),
          List.of(
              "DIR/ctx-ranges.bin|Transaction range roots store (and ctx-ranges.bin.ckpt).",
              "DIR/cdb-digests.bin|Immutable file digest store (and cdb-digests.bin.crc)."),
          List.of(
              "0|Both roots match.",
              "1|Any mismatch, any store that is absent, refused on open, or covers no listed"
                  + " certificate (NOT VERIFIED), or a certificate chain that fails.",
              "2|Bad arguments."),
          List.of("bean-mithril-history-backfill(1)", "bean-node(1)"),
          false);

  /** MithrilHistoryBackfillMain. */
  public static final CliTool BACKFILL =
      new CliTool(
          "bean-mithril-history-backfill",
          "com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain",
          "build the Mithril history stores for a span of immutable chunks",
          "bean-mithril-history-backfill downloads Mithril's own cardano-database immutable"
              + " archives over a requested chunk span, verifies them, and fills ctx-ranges.bin"
              + " and cdb-digests.bin in --work-dir. Copy those two small files (plus"
              + " backfill.cursor to resume later) to the node. It is never invoked from the"
              + " live node.\n\n"
              + "The tool takes a single-writer lock on --work-dir; a second process on the same"
              + " directory is refused. A verification failure is never retried.",
          List.of("SPAN", "SOURCE", "TUNING"),
          List.of(
              of("SPAN", "--network", "NAME", "mainnet", "mainnet, preprod or preview."),
              of("SPAN", "--from-chunk", "N", "0",
                  "First immutable-file number to backfill."),
              of("SPAN", "--to-chunk", "N", "required",
                  "Last immutable-file number to backfill, inclusive."),
              of("SPAN", "--work-dir", "DIR", "required",
                  "Holds ctx-ranges.bin (with .ckpt), cdb-digests.bin and backfill.cursor."),
              of("SOURCE", "--digests-file", "FILE", null,
                  "A local certified digests-list JSON. Give this or --digests-url."),
              of("SOURCE", "--digests-url", "URL", null,
                  "Fetch the certified digests list from this URL at startup."),
              of("SOURCE", "--cdn-template", "URL", "the mainnet template (mainnet only)",
                  "The immutable-archive URL template with an {immutable_file_number}"
                      + " placeholder. Required on other networks."),
              of("SOURCE", "--genesis-hash", "HEX", "the built-in anchor (mainnet only)",
                  "The configured genesis hash."),
              of("SOURCE", "--aggregator", "URL", "the network's public aggregator",
                  "The Mithril aggregator that certifies the digest list."),
              of("TUNING", "--fetch-threads", "N", "8",
                  "Archives fetched in parallel, 1 to 64. 1 is a backup for diagnosis."),
              of("TUNING", "--per-range-fsync", null, "off",
                  "Backup, for diagnosis only: make every 15-block range durable on its own."
                      + " The default is one durable commit per chunk."),
              of("TUNING", "--fetch-retry-minutes", "N", "30",
                  "Keep retrying one chunk's network-class fetch failure for up to N minutes of"
                      + " wall-clock time, 0 to 1440. 0 turns retry off.")),
          List.of(
              "DIR/ctx-ranges.bin|Transaction range roots store.",
              "DIR/cdb-digests.bin|Immutable file digest store.",
              "DIR/backfill.cursor|Resume cursor."),
          List.of("0|Backfill complete.", "1|Failure; the message is on standard error."),
          List.of("bean-mithril-store-verify(1)", "bean-turbo-sync(1)", "bean-node(1)"),
          false);

  public static final List<CliTool> ALL = List.of(NODE, TURBO, STORE_VERIFY, BACKFILL);
}
