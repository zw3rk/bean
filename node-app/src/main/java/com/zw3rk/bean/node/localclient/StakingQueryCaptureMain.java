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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries.Credential;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The raw-LSQ staking-query <b>capture tool</b> (n2c-staking-queries I6). Connects as an N2C client
 * to a node's local Unix-domain socket (a stock cardano-node oracle, or a running bean), runs each
 * of the nine staking queries, and writes every reply's <b>raw {@code MsgResult} payload CBOR</b>
 * verbatim (a {@code .cbor} binary + a {@code .hex} text twin) to an output directory — one file
 * per query. Nothing is re-encoded; the exact reply bytes are preserved, so the goldens it produces
 * from a stock node can be compared byte-for-byte against bean's encoder in {@code
 * StakingQueryGoldenCrossCheckIT}.
 *
 * <p>The credential-filtered queries (10/17/22/28) need an identical argument set on both the
 * oracle and bean. The pool-id set for the pool-filtered queries (17, and the GetCBOR filters) is
 * derived from the live {@code GetStakePools} reply (the first {@code --max-pools} ids the node
 * reports), so the same node supplies its own argument. Stake credentials have no "list all" query,
 * so they come from {@code --creds} (the operator supplies a representative set, e.g. from {@code
 * cardano-cli query stake-address-info} or a known delegator); without it the credential-filtered
 * queries are captured with the empty set (still a valid, byte-comparable reply: the empty maps).
 *
 * <pre>
 *   --socket &lt;path&gt;      the node's N2C Unix-domain socket          (required)
 *   --out    &lt;dir&gt;       output directory for the per-query files    (required)
 *   --magic  &lt;n&gt;         network magic (Preview 2, Preprod 1, …)     (default 2)
 *   --era    &lt;n&gt;         era telescope index for the query envelope  (default 6 = Conway)
 *   --creds  &lt;hex,…&gt;     stake credentials to query; each "K:&lt;hex28&gt;" (key) or "S:&lt;hex28&gt;"
 *                          (script), or a bare &lt;hex28&gt; (assumed key-hash)   (optional)
 *   --pools  &lt;hex,…&gt;     pool ids (hex28) for the pool-filtered queries; default = the first
 *                          --max-pools from GetStakePools                     (optional)
 *   --max-pools &lt;n&gt;      cap the derived pool-id set                  (default 8)
 * </pre>
 */
public final class StakingQueryCaptureMain {

  private static final HexFormat HEX = HexFormat.of();

  private StakingQueryCaptureMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parseArgs(args);
    Path socket = Path.of(require(opts, "socket"));
    Path out = Path.of(require(opts, "out"));
    long magic = Long.parseLong(opts.getOrDefault("magic", "2"));
    int era =
        Integer.parseInt(opts.getOrDefault("era", String.valueOf(StakingLsqQueries.conwayEra())));
    int maxPools = Integer.parseInt(opts.getOrDefault("max-pools", "8"));
    List<Credential> creds = parseCreds(opts.get("creds"));

    Files.createDirectories(out);
    System.out.printf(
        "🔌 connecting to %s (magic %d, era %d) → capturing staking-query goldens to %s%n",
        socket, magic, era, out);

    try (NodeToClientSession session = NodeToClientSession.connect(socket, magic)) {
      System.out.printf("🤝 N2C handshake OK (version %d)%n", session.negotiatedVersion());

      // (1) GetStakePools — also the source of the pool-id set for the pool-filtered queries.
      byte[] stakePools =
          capture(session, out, "getStakePools", StakingLsqQueries.getStakePools(era));
      List<byte[]> poolIds =
          opts.containsKey("pools")
              ? parsePools(opts.get("pools"))
              : derivePoolIds(stakePools, maxPools);
      System.out.printf("🏊 using %d pool id(s) for the pool-filtered queries%n", poolIds.size());

      byte[] credSet = StakingLsqQueries.credentialSet(creds);
      byte[] poolSet = StakingLsqQueries.poolIdSet(poolIds);

      // (2) credential-filtered queries.
      capture(
          session,
          out,
          "getFilteredDelegationsAndRewardAccounts",
          StakingLsqQueries.getFilteredDelegationsAndRewards(era, credSet));
      capture(
          session,
          out,
          "getStakeDelegDeposits",
          StakingLsqQueries.getStakeDelegDeposits(era, credSet));
      capture(
          session,
          out,
          "getFilteredVoteDelegatees",
          StakingLsqQueries.getFilteredVoteDelegatees(era, credSet));

      // (3) pool-filtered queries.
      capture(
          session, out, "getStakePoolParams", StakingLsqQueries.getStakePoolParams(era, poolSet));
      capture(
          session,
          out,
          "getPoolState",
          StakingLsqQueries.getPoolState(era, poolIds.isEmpty() ? null : poolSet));
      capture(
          session,
          out,
          "getStakeSnapshots",
          StakingLsqQueries.getStakeSnapshots(era, poolIds.isEmpty() ? null : poolSet));

      // (4) whole-state queries.
      capture(session, out, "getStakeDistribution2", StakingLsqQueries.getStakeDistribution2(era));
      capture(
          session,
          out,
          "getProposals",
          StakingLsqQueries.getProposals(era, StakingLsqQueries.emptyGovActionIdSet()));

      // Record the exact arguments used, so the offline golden test asks bean the identical query.
      writeManifest(out, era, magic, creds, poolIds);
    }
    System.out.printf("✅ captured 9 staking-query goldens to %s%n", out);
  }

  /** Run one query, write its raw reply payload (binary + hex), and return the bytes. */
  private static byte[] capture(
      NodeToClientSession session, Path out, String name, byte[] queryCbor) throws Exception {
    byte[] reply =
        switch (session.query(queryCbor)) {
          case NodeToClientSession.QueryResult.Success success -> success.resultCbor();
          case NodeToClientSession.QueryResult.Failure failure ->
              throw new IllegalStateException(
                  "LSQ "
                      + failure.stage()
                      + " failed for "
                      + name
                      + " (code "
                      + failure.code()
                      + ")");
        };
    Files.write(out.resolve(name + ".cbor"), reply);
    Files.writeString(out.resolve(name + ".hex"), HEX.formatHex(reply) + "\n");
    System.out.printf("  • %-44s %d bytes%n", name, reply.length);
    return reply;
  }

  /**
   * Derive the pool-id set from a captured {@code GetStakePools} reply ({@code [set<bytes28>]}):
   * read the {@code [result]} QueryIfCurrent success envelope (a one-element list, {@code 0x81
   * <result>} = {@code encodeEitherMismatch Right} with the HardFork enabled — NOT {@code [1,
   * result]}) and the set, returning the first {@code max} ids. Tolerates the definite / indefinite
   * array forms and an optional {@code 258} set tag.
   */
  static List<byte[]> derivePoolIds(byte[] stakePoolsReply, int max) {
    CborReader r = new CborReader(MemorySegment.ofArray(stakePoolsReply));
    long env = r.readArrayHeader(); // [result] — a one-element success envelope
    if (env != 1) {
      throw new IllegalStateException(
          "GetStakePools reply not a QueryIfCurrent success: envelope arity " + env);
    }
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional 258 set tag
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    List<byte[]> ids = new ArrayList<>();
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      byte[] id = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      if (ids.size() < max) {
        ids.add(id);
      } else if (!indef) {
        break; // definite: we have enough, no need to read the rest
      }
      // indefinite: must keep reading to find the break, but stop collecting past max
    }
    return ids;
  }

  /** Parse {@code --creds K:hex,S:hex,hex} into credentials (bare = key hash). */
  static List<Credential> parseCreds(String spec) {
    List<Credential> creds = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return creds;
    }
    for (String tok : spec.split(",")) {
      String t = tok.trim();
      if (t.isEmpty()) {
        continue;
      }
      if (t.startsWith("S:") || t.startsWith("s:")) {
        creds.add(Credential.scriptHash(HEX.parseHex(t.substring(2))));
      } else if (t.startsWith("K:") || t.startsWith("k:")) {
        creds.add(Credential.keyHash(HEX.parseHex(t.substring(2))));
      } else {
        creds.add(Credential.keyHash(HEX.parseHex(t)));
      }
    }
    return creds;
  }

  /** Parse {@code --pools hex,hex} into 28-byte pool ids. */
  static List<byte[]> parsePools(String spec) {
    List<byte[]> ids = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return ids;
    }
    for (String tok : spec.split(",")) {
      String t = tok.trim();
      if (!t.isEmpty()) {
        ids.add(HEX.parseHex(t));
      }
    }
    return ids;
  }

  /**
   * Record the exact era / magic / cred / pool arguments used (the test re-uses these verbatim).
   */
  private static void writeManifest(
      Path out, int era, long magic, List<Credential> creds, List<byte[]> poolIds)
      throws Exception {
    StringBuilder sb = new StringBuilder();
    sb.append("# staking-query capture manifest (n2c-staking-queries I6)\n");
    sb.append("era=").append(era).append('\n');
    sb.append("magic=").append(magic).append('\n');
    StringBuilder credStr = new StringBuilder();
    for (Credential c : creds) {
      if (credStr.length() > 0) {
        credStr.append(',');
      }
      credStr.append(c.script() ? "S:" : "K:").append(HEX.formatHex(c.hash()));
    }
    sb.append("creds=").append(credStr).append('\n');
    StringBuilder poolStr = new StringBuilder();
    for (byte[] id : poolIds) {
      if (poolStr.length() > 0) {
        poolStr.append(',');
      }
      poolStr.append(HEX.formatHex(id));
    }
    sb.append("pools=").append(poolStr).append('\n');
    Files.writeString(out.resolve("manifest.txt"), sb.toString());
  }

  private static Map<String, String> parseArgs(String[] args) {
    Map<String, String> opts = new LinkedHashMap<>();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      if (a.startsWith("--")) {
        String key = a.substring(2);
        String value = (i + 1 < args.length && !args[i + 1].startsWith("--")) ? args[++i] : "true";
        opts.put(key, value);
      }
    }
    return opts;
  }

  private static String require(Map<String, String> opts, String key) {
    String v = opts.get(key);
    if (v == null) {
      throw new IllegalArgumentException("missing required --" + key);
    }
    return v;
  }
}
