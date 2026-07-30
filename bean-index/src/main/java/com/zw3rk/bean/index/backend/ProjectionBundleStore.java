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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerProjection.GovernanceState;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTrade;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Deterministic CBOR projection snapshot files for an LSM generation. */
public final class ProjectionBundleStore {

  public static final int FORMAT_VERSION = 1;
  public static final String HANDLE = "handle";
  public static final String DEX_POOLS = "dex-pools";
  public static final String DEX_TRADES = "dex-trades";
  public static final String LEDGER = "ledger";
  private static final String MAGIC = "bean-index-projection";
  private static final HexFormat HEX = HexFormat.of();

  private ProjectionBundleStore() {}

  public record Bundle(
      HandleIndex.Snapshot handles,
      DexPoolTracker.Snapshot dexPools,
      DexTradeTracker.Snapshot dexTrades,
      LedgerProjection.Snapshot ledger) {
    public Bundle {
      Objects.requireNonNull(handles, "handles");
      Objects.requireNonNull(dexPools, "dexPools");
      Objects.requireNonNull(dexTrades, "dexTrades");
      Objects.requireNonNull(ledger, "ledger");
      requireSameTip(handles.tip(), dexPools.tip(), DEX_POOLS);
      requireSameTip(handles.tip(), dexTrades.tip(), DEX_TRADES);
      requireSameTip(handles.tip(), ledger.tip(), LEDGER);
    }

    public IndexPoint tip() {
      return handles.tip();
    }
  }

  public static List<ProjectionSnapshot> writeBundle(Path projectionsDir, Bundle bundle)
      throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Objects.requireNonNull(bundle, "bundle");
    Files.createDirectories(projectionsDir);
    List<ProjectionSnapshot> snapshots = new ArrayList<>();
    snapshots.add(
        writeFile(projectionsDir, HANDLE, bundle.tip(), w -> writeHandle(w, bundle.handles())));
    snapshots.add(
        writeFile(
            projectionsDir, DEX_POOLS, bundle.tip(), w -> writeDexPools(w, bundle.dexPools())));
    snapshots.add(
        writeFile(
            projectionsDir, DEX_TRADES, bundle.tip(), w -> writeDexTrades(w, bundle.dexTrades())));
    snapshots.add(
        writeFile(projectionsDir, LEDGER, bundle.tip(), w -> writeLedger(w, bundle.ledger())));
    return List.copyOf(snapshots);
  }

  public static Bundle readBundle(Path projectionsDir, List<ProjectionSnapshot> snapshots)
      throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Map<String, ProjectionSnapshot> byName = new LinkedHashMap<>();
    for (ProjectionSnapshot snapshot : snapshots) {
      byName.put(snapshot.name(), snapshot);
    }
    return new Bundle(
        readHandle(fileFor(projectionsDir, byName, HANDLE)),
        readDexPools(fileFor(projectionsDir, byName, DEX_POOLS)),
        readDexTrades(fileFor(projectionsDir, byName, DEX_TRADES)),
        readLedger(fileFor(projectionsDir, byName, LEDGER)));
  }

  public static HandleIndex.Snapshot readHandle(Path file) throws IOException {
    CborReader r = reader(file);
    IndexPoint headerTip = readHeader(r, HANDLE);
    long n = requireArray(r, 3, "handle payload");
    List<byte[]> policies = readBytesList(r);
    IndexPoint tip = readPoint(r);
    requireSameTip(headerTip, tip, HANDLE);
    Map<String, List<HandleIndex.Move>> history = new LinkedHashMap<>();
    readMap(
        r,
        "handle history",
        () -> {
          String handle = r.readTextString();
          List<HandleIndex.Move> moves = new ArrayList<>();
          readArray(r, "handle moves", () -> moves.add(readHandleMove(r)));
          history.put(handle, moves);
        });
    requireConsumed(r);
    return new HandleIndex.Snapshot(policies, tip, history);
  }

  public static DexPoolTracker.Snapshot readDexPools(Path file) throws IOException {
    CborReader r = reader(file);
    IndexPoint headerTip = readHeader(r, DEX_POOLS);
    long n = requireArray(r, 2, "dex-pools payload");
    IndexPoint tip = readPoint(r);
    requireSameTip(headerTip, tip, DEX_POOLS);
    Map<String, PoolState> latest = new LinkedHashMap<>();
    readMap(r, "dex pool latest", () -> latest.put(r.readTextString(), readPoolState(r)));
    requireConsumed(r);
    return new DexPoolTracker.Snapshot(tip, latest);
  }

  public static DexTradeTracker.Snapshot readDexTrades(Path file) throws IOException {
    CborReader r = reader(file);
    IndexPoint headerTip = readHeader(r, DEX_TRADES);
    long n = requireArray(r, 4, "dex-trades payload");
    IndexPoint tip = readPoint(r);
    requireSameTip(headerTip, tip, DEX_TRADES);
    Map<String, PoolState> prevPool = new LinkedHashMap<>();
    readMap(
        r, "dex trade previous pools", () -> prevPool.put(r.readTextString(), readPoolState(r)));
    Map<String, DexTradeTracker.PairVolume> byPair = new LinkedHashMap<>();
    readMap(r, "dex trade volumes", () -> byPair.put(r.readTextString(), readPairVolume(r)));
    Map<String, List<DexTrade>> recent = new LinkedHashMap<>();
    readMap(
        r,
        "dex trade recent",
        () -> {
          String pair = r.readTextString();
          List<DexTrade> trades = new ArrayList<>();
          readArray(r, "dex trade recent list", () -> trades.add(readDexTrade(r)));
          recent.put(pair, trades);
        });
    requireConsumed(r);
    return new DexTradeTracker.Snapshot(tip, prevPool, byPair, recent);
  }

  public static LedgerProjection.Snapshot readLedger(Path file) throws IOException {
    CborReader r = reader(file);
    IndexPoint headerTip = readHeader(r, LEDGER);
    long n = requireArray(r, 11, "ledger payload");
    IndexPoint tip = readPoint(r);
    requireSameTip(headerTip, tip, LEDGER);
    Map<String, byte[]> pools = new LinkedHashMap<>();
    readMap(r, "ledger pools", () -> pools.put(r.readTextString(), readBytes(r)));
    Map<String, LedgerStateEventProjection.Anchor> poolMetadata = new LinkedHashMap<>();
    readMap(
        r,
        "ledger pool metadata",
        () -> poolMetadata.put(r.readTextString(), readRegistryAnchor(r)));
    Map<String, LedgerProjection.PoolParams> poolParams = new LinkedHashMap<>();
    readMap(r, "ledger pool params", () -> poolParams.put(r.readTextString(), readPoolParams(r)));
    Map<LedgerStateEventProjection.Credential, byte[]> delegations = new LinkedHashMap<>();
    readMap(
        r, "ledger delegations", () -> delegations.put(readRegistryCredential(r), readBytes(r)));
    Set<LedgerStateEventProjection.Credential> dreps = new LinkedHashSet<>();
    readArray(r, "ledger dreps", () -> dreps.add(readRegistryCredential(r)));
    Map<LedgerStateEventProjection.Credential, LedgerStateEventProjection.Anchor> drepAnchors =
        new LinkedHashMap<>();
    readMap(
        r,
        "ledger drep anchors",
        () -> drepAnchors.put(readRegistryCredential(r), readRegistryAnchor(r)));
    Map<String, Anchor> proposalAnchors = readStringAnchorMap(r, "ledger proposal anchors");
    Map<String, Anchor> constitutionAnchors = readStringAnchorMap(r, "ledger constitution anchors");
    Map<String, Anchor> voteAnchors = readStringAnchorMap(r, "ledger vote anchors");
    GovernanceState governance = readGovernanceState(r);
    requireConsumed(r);
    return new LedgerProjection.Snapshot(
        tip,
        pools,
        poolMetadata,
        poolParams,
        delegations,
        dreps,
        drepAnchors,
        proposalAnchors,
        constitutionAnchors,
        voteAnchors,
        governance);
  }

  private interface Writer {
    void write(CborWriter w);
  }

  private interface ReaderAction {
    void read();
  }

  private static ProjectionSnapshot writeFile(
      Path projectionsDir, String name, IndexPoint tip, Writer payload) throws IOException {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(5).writeText(MAGIC).writeUInt(FORMAT_VERSION).writeText(name);
    writePoint(w, tip);
    payload.write(w);
    byte[] bytes = w.toByteArray();
    String hash = sha256(bytes);
    Path file = projectionsDir.resolve(name + "-" + hash + ".cbor");
    if (Files.isRegularFile(file)
        && hash.equals(ProjectionSnapshot.forFile(name, FORMAT_VERSION, tip, file).contentHash())) {
      return new ProjectionSnapshot(name, FORMAT_VERSION, tip, hash, file.getFileName().toString());
    }
    Path tmp = Files.createTempFile(projectionsDir, "." + name + "-" + hash + "-", ".tmp");
    writeAtomically(file, tmp, bytes);
    return new ProjectionSnapshot(name, FORMAT_VERSION, tip, hash, file.getFileName().toString());
  }

  private static void writeAtomically(Path target, Path tmp, byte[] bytes) throws IOException {
    try (FileChannel channel =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(bytes));
      channel.force(true);
    }
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    forceDirectory(target.getParent());
  }

  private static void forceDirectory(Path dir) throws IOException {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
        return;
      }
      throw e;
    }
  }

  private static CborReader reader(Path file) throws IOException {
    return new CborReader(MemorySegment.ofArray(Files.readAllBytes(file)));
  }

  private static String sha256(byte[] bytes) {
    try {
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static IndexPoint readHeader(CborReader r, String expectedName) {
    requireArray(r, 5, "projection file");
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported projection magic " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported projection format version " + version);
    }
    String name = r.readTextString();
    if (!expectedName.equals(name)) {
      throw new IllegalStateException("expected projection " + expectedName + " but found " + name);
    }
    return readPoint(r);
  }

  private static Path fileFor(
      Path projectionsDir, Map<String, ProjectionSnapshot> snapshots, String name) {
    ProjectionSnapshot snapshot = snapshots.get(name);
    if (snapshot == null) {
      throw new IllegalStateException("missing projection snapshot metadata for " + name);
    }
    return snapshot.resolveUnder(projectionsDir);
  }

  private static void writeHandle(CborWriter w, HandleIndex.Snapshot snapshot) {
    w.writeArrayHeader(3);
    writeBytesList(w, snapshot.policies());
    writePoint(w, snapshot.tip());
    w.writeMapHeader(snapshot.history().size());
    snapshot
        .history()
        .forEach(
            (handle, moves) -> {
              w.writeText(handle).writeArrayHeader(moves.size());
              moves.forEach(
                  move -> w.writeArrayHeader(2).writeBytes(move.address()).writeUInt(move.slot()));
            });
  }

  private static void writeDexPools(CborWriter w, DexPoolTracker.Snapshot snapshot) {
    w.writeArrayHeader(2);
    writePoint(w, snapshot.tip());
    w.writeMapHeader(snapshot.latest().size());
    snapshot
        .latest()
        .forEach((poolId, state) -> w.writeText(poolId).writeEncoded(encodePoolState(state)));
  }

  private static void writeDexTrades(CborWriter w, DexTradeTracker.Snapshot snapshot) {
    w.writeArrayHeader(4);
    writePoint(w, snapshot.tip());
    w.writeMapHeader(snapshot.prevPool().size());
    snapshot
        .prevPool()
        .forEach((poolId, state) -> w.writeText(poolId).writeEncoded(encodePoolState(state)));
    w.writeMapHeader(snapshot.byPair().size());
    snapshot
        .byPair()
        .forEach(
            (pair, volume) -> {
              w.writeText(pair)
                  .writeArrayHeader(2)
                  .writeInteger(volume.adaVolume())
                  .writeUInt(volume.tradeCount());
            });
    w.writeMapHeader(snapshot.recent().size());
    snapshot
        .recent()
        .forEach(
            (pair, trades) -> {
              w.writeText(pair).writeArrayHeader(trades.size());
              trades.forEach(trade -> w.writeEncoded(encodeDexTrade(trade)));
            });
  }

  private static void writeLedger(CborWriter w, LedgerProjection.Snapshot snapshot) {
    w.writeArrayHeader(11);
    writePoint(w, snapshot.tip());
    w.writeMapHeader(snapshot.pools().size());
    snapshot.pools().forEach((poolId, vrf) -> w.writeText(poolId).writeBytes(vrf));
    w.writeMapHeader(snapshot.poolMetadata().size());
    snapshot
        .poolMetadata()
        .forEach((poolId, ref) -> w.writeText(poolId).writeEncoded(encodeRegistryAnchor(ref)));
    w.writeMapHeader(snapshot.poolParams().size());
    snapshot
        .poolParams()
        .forEach((poolId, params) -> w.writeText(poolId).writeEncoded(encodePoolParams(params)));
    w.writeMapHeader(snapshot.delegations().size());
    snapshot
        .delegations()
        .forEach(
            (stake, poolId) -> {
              writeRegistryCredential(w, stake);
              w.writeBytes(poolId);
            });
    w.writeArrayHeader(snapshot.dreps().size());
    snapshot.dreps().forEach(drep -> writeRegistryCredential(w, drep));
    w.writeMapHeader(snapshot.drepAnchors().size());
    snapshot
        .drepAnchors()
        .forEach(
            (drep, anchor) -> {
              writeRegistryCredential(w, drep);
              w.writeEncoded(encodeRegistryAnchor(anchor));
            });
    writeStringAnchorMap(w, snapshot.proposalAnchors());
    writeStringAnchorMap(w, snapshot.constitutionAnchors());
    writeStringAnchorMap(w, snapshot.voteAnchors());
    writeGovernanceState(w, snapshot.governance());
  }

  private static byte[] encodePoolState(PoolState state) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(15).writeText(state.dex().name()).writeText(state.poolId());
    writeAsset(w, state.assetA());
    w.writeInteger(state.reserveA());
    writeAsset(w, state.assetB());
    w.writeInteger(state.reserveB())
        .writeUInt(state.feeNumerator())
        .writeUInt(state.feeDenominator())
        .writeUInt(state.bidFeeNumerator())
        .writeUInt(state.bidFeeDenominator())
        .writeUInt(state.askFeeNumerator())
        .writeUInt(state.askFeeDenominator())
        .writeUInt(state.slot())
        .writeUInt(state.blockNo())
        .writeText(state.txId());
    return w.toByteArray();
  }

  private static PoolState readPoolState(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 11 && n != 15) {
      throw new IllegalStateException("pool state expected 11 or 15 entries but found " + n);
    }
    Dex dex = Dex.valueOf(r.readTextString());
    String poolId = r.readTextString();
    Optional<AssetId> assetA = readAsset(r);
    BigInteger reserveA = r.readBigInteger();
    Optional<AssetId> assetB = readAsset(r);
    BigInteger reserveB = r.readBigInteger();
    int feeNumerator = Math.toIntExact(r.readUInt());
    int feeDenominator = Math.toIntExact(r.readUInt());
    int bidFeeNumerator = feeNumerator;
    int bidFeeDenominator = feeDenominator;
    int askFeeNumerator = feeNumerator;
    int askFeeDenominator = feeDenominator;
    if (n == 15) {
      bidFeeNumerator = Math.toIntExact(r.readUInt());
      bidFeeDenominator = Math.toIntExact(r.readUInt());
      askFeeNumerator = Math.toIntExact(r.readUInt());
      askFeeDenominator = Math.toIntExact(r.readUInt());
    }
    return new PoolState(
        dex,
        poolId,
        assetA,
        reserveA,
        assetB,
        reserveB,
        feeNumerator,
        feeDenominator,
        bidFeeNumerator,
        bidFeeDenominator,
        askFeeNumerator,
        askFeeDenominator,
        r.readUInt(),
        r.readUInt(),
        r.readTextString());
  }

  private static byte[] encodeDexTrade(DexTrade trade) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10).writeText(trade.dex().name()).writeText(trade.poolId());
    writeAsset(w, trade.assetIn());
    w.writeInteger(trade.amountIn());
    writeAsset(w, trade.assetOut());
    w.writeInteger(trade.amountOut())
        .writeUInt(trade.slot())
        .writeUInt(trade.blockNo())
        .writeText(trade.txId());
    writeOrderDetail(w, trade.orderDetail());
    return w.toByteArray();
  }

  private static DexTrade readDexTrade(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 9 && n != 10) {
      throw new IllegalStateException("dex trade expected 9 or 10 entries but found " + n);
    }
    Dex dex = Dex.valueOf(r.readTextString());
    String poolId = r.readTextString();
    Optional<AssetId> assetIn = readAsset(r);
    BigInteger amountIn = r.readBigInteger();
    Optional<AssetId> assetOut = readAsset(r);
    BigInteger amountOut = r.readBigInteger();
    long slot = r.readUInt();
    long blockNo = r.readUInt();
    String txId = r.readTextString();
    Optional<DexTrade.OrderDetail> orderDetail = n == 10 ? readOrderDetail(r) : Optional.empty();
    return new DexTrade(
        dex, poolId, assetIn, amountIn, assetOut, amountOut, slot, blockNo, txId, orderDetail);
  }

  private static DexTradeTracker.PairVolume readPairVolume(CborReader r) {
    requireArray(r, 2, "pair volume");
    return new DexTradeTracker.PairVolume(r.readBigInteger(), r.readUInt());
  }

  private static byte[] encodePoolParams(LedgerProjection.PoolParams params) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7)
        .writeUInt(params.pledge())
        .writeUInt(params.cost())
        .writeText(Double.toHexString(params.margin()))
        .writeBytes(params.rewardAccount());
    writeBytesList(w, params.owners());
    w.writeArrayHeader(params.relays().size());
    params.relays().forEach(w::writeText);
    writeOptionalUInt(w, params.retiredEpoch());
    return w.toByteArray();
  }

  private static LedgerProjection.PoolParams readPoolParams(CborReader r) {
    requireArray(r, 7, "pool params");
    long pledge = r.readUInt();
    long cost = r.readUInt();
    double margin = Double.valueOf(r.readTextString());
    byte[] reward = readBytes(r);
    List<byte[]> owners = readBytesList(r);
    List<String> relays = new ArrayList<>();
    readArray(r, "pool relays", () -> relays.add(r.readTextString()));
    Optional<Long> retired = readOptionalUInt(r);
    return new LedgerProjection.PoolParams(pledge, cost, margin, reward, owners, relays, retired);
  }

  private static byte[] encodeRegistryAnchor(LedgerStateEventProjection.Anchor anchor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeText(anchor.url()).writeBytes(anchor.hash());
    return w.toByteArray();
  }

  private static LedgerStateEventProjection.Anchor readRegistryAnchor(CborReader r) {
    requireArray(r, 2, "registry anchor");
    return new LedgerStateEventProjection.Anchor(r.readTextString(), readBytes(r));
  }

  private static byte[] encodeAnchor(Anchor anchor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeText(anchor.url()).writeBytes(anchor.hash());
    return w.toByteArray();
  }

  private static Anchor readAnchor(CborReader r) {
    requireArray(r, 2, "anchor");
    return new Anchor(r.readTextString(), readBytes(r));
  }

  private static HandleIndex.Move readHandleMove(CborReader r) {
    requireArray(r, 2, "handle move");
    return new HandleIndex.Move(readBytes(r), r.readUInt());
  }

  private static void writeGovernanceState(CborWriter w, GovernanceState governance) {
    w.writeArrayHeader(2);
    w.writeMapHeader(governance.tabledProposals().size());
    governance
        .tabledProposals()
        .forEach(
            (id, proposal) -> {
              writeActionId(w, id);
              writeProposal(w, proposal);
            });
    w.writeMapHeader(governance.votes().size());
    governance
        .votes()
        .forEach(
            (id, byVoter) -> {
              writeActionId(w, id);
              w.writeMapHeader(byVoter.size());
              byVoter.forEach(
                  (voter, vote) -> {
                    writeVoter(w, voter);
                    w.writeText(vote.name());
                  });
            });
  }

  private static GovernanceState readGovernanceState(CborReader r) {
    requireArray(r, 2, "gov state");
    Map<ActionId, Proposal> tabled = new LinkedHashMap<>();
    readMap(
        r,
        "gov tabled proposals",
        () -> {
          ActionId id = readActionId(r);
          tabled.put(id, readProposal(r, id));
        });
    Map<ActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    readMap(
        r,
        "gov votes",
        () -> {
          ActionId id = readActionId(r);
          Map<Voter, Vote> perVoter = new LinkedHashMap<>();
          readMap(
              r,
              "gov votes per voter",
              () -> perVoter.put(readVoter(r), Vote.valueOf(r.readTextString())));
          votes.put(id, perVoter);
        });
    return new GovernanceState(tabled, votes);
  }

  private static void writeProposal(CborWriter w, Proposal proposal) {
    w.writeArrayHeader(4).writeUInt(proposal.deposit()).writeBytes(proposal.rewardAccount());
    writeGovAction(w, proposal.action());
    writeOptionalAnchor(w, proposal.anchor());
  }

  private static Proposal readProposal(CborReader r, ActionId id) {
    requireArray(r, 4, "gov proposal");
    return new Proposal(id, r.readUInt(), readBytes(r), readGovAction(r), readOptionalAnchor(r));
  }

  private static void writeGovAction(
      CborWriter w, LedgerGovernanceProjection.GovernanceAction action) {
    switch (action) {
      case LedgerGovernanceProjection.ParameterChange a -> {
        w.writeArrayHeader(4).writeUInt(0);
        writeOptionalActionId(w, a.previousActionId());
        w.writeBytes(a.protocolParameterUpdate());
        writeOptionalBytes(w, a.guardrailScriptHash());
      }
      case LedgerGovernanceProjection.HardForkInitiation a -> {
        w.writeArrayHeader(4).writeUInt(1);
        writeOptionalActionId(w, a.previousActionId());
        w.writeUInt(a.protocolVersion().major()).writeUInt(a.protocolVersion().minor());
      }
      case LedgerGovernanceProjection.TreasuryWithdrawals a -> {
        w.writeArrayHeader(5).writeUInt(2);
        writeBytesList(
            w,
            a.withdrawals().stream()
                .map(LedgerGovernanceProjection.Withdrawal::rewardAccount)
                .toList());
        w.writeArrayHeader(a.withdrawals().size());
        a.withdrawals().forEach(withdrawal -> w.writeUInt(withdrawal.coin()));
        w.writeUInt(treasuryTotal(a.withdrawals()));
        writeOptionalBytes(w, a.guardrailScriptHash());
      }
      case LedgerGovernanceProjection.NoConfidence a -> {
        w.writeArrayHeader(2).writeUInt(3);
        writeOptionalActionId(w, a.previousActionId());
      }
      case LedgerGovernanceProjection.UpdateCommittee a -> {
        w.writeArrayHeader(5).writeUInt(4);
        writeOptionalActionId(w, a.previousActionId());
        w.writeArrayHeader(a.removed().size());
        a.removed().forEach(c -> writeCredential(w, c));
        w.writeArrayHeader(a.added().size());
        a.added()
            .forEach(
                m -> {
                  w.writeArrayHeader(2);
                  writeCredential(w, m.coldCredential());
                  w.writeUInt(m.epoch());
                });
        w.writeArrayHeader(2)
            .writeInteger(a.quorum().numerator())
            .writeInteger(a.quorum().denominator());
      }
      case LedgerGovernanceProjection.NewConstitution a -> {
        w.writeArrayHeader(4).writeUInt(5);
        writeOptionalActionId(w, a.previousActionId());
        writeOptionalBytes(w, a.guardrailScriptHash());
        writeOptionalAnchor(w, a.anchor());
      }
      case LedgerGovernanceProjection.InfoAction ignored -> w.writeArrayHeader(1).writeUInt(6);
    }
  }

  private static LedgerGovernanceProjection.GovernanceAction readGovAction(CborReader r) {
    long n = r.readArrayHeader();
    int tag = Math.toIntExact(r.readUInt());
    return switch (tag) {
      case 0 -> {
        requireCount(n, 4, "parameter change");
        yield new LedgerGovernanceProjection.ParameterChange(
            readOptionalActionId(r), readBytes(r), readOptionalBytes(r));
      }
      case 1 -> {
        requireCount(n, 4, "hard fork initiation");
        yield new LedgerGovernanceProjection.HardForkInitiation(
            readOptionalActionId(r),
            new LedgerGovernanceProjection.ProtocolVersion(r.readUInt(), r.readUInt()));
      }
      case 2 -> {
        requireCount(n, 5, "treasury withdrawals");
        List<byte[]> rewards = readBytesList(r);
        List<Long> coins = new ArrayList<>();
        readArray(r, "treasury withdrawal coins", () -> coins.add(r.readUInt()));
        long storedTotal = r.readUInt();
        if (rewards.size() != coins.size()) {
          throw new IllegalStateException(
              "treasury withdrawal accounts and coins have different cardinality");
        }
        List<LedgerGovernanceProjection.Withdrawal> withdrawals = new ArrayList<>(rewards.size());
        for (int index = 0; index < rewards.size(); index++) {
          withdrawals.add(
              new LedgerGovernanceProjection.Withdrawal(rewards.get(index), coins.get(index)));
        }
        long derivedTotal = treasuryTotal(withdrawals);
        if (storedTotal != derivedTotal) {
          throw new IllegalStateException(
              "treasury total " + storedTotal + " does not match derived total " + derivedTotal);
        }
        yield new LedgerGovernanceProjection.TreasuryWithdrawals(withdrawals, readOptionalBytes(r));
      }
      case 3 -> {
        requireCount(n, 2, "no confidence");
        yield new LedgerGovernanceProjection.NoConfidence(readOptionalActionId(r));
      }
      case 4 -> {
        requireCount(n, 5, "update committee");
        Optional<ActionId> prev = readOptionalActionId(r);
        List<Credential> removed = new ArrayList<>();
        readArray(r, "removed committee credentials", () -> removed.add(readCredential(r)));
        List<LedgerGovernanceProjection.CommitteeMember> added = new ArrayList<>();
        readArray(
            r,
            "added committee credentials",
            () -> {
              requireArray(r, 2, "committee member");
              added.add(
                  new LedgerGovernanceProjection.CommitteeMember(readCredential(r), r.readUInt()));
            });
        requireArray(r, 2, "committee quorum");
        yield new LedgerGovernanceProjection.UpdateCommittee(
            prev,
            removed,
            added,
            new LedgerGovernanceProjection.Rational(r.readBigInteger(), r.readBigInteger()));
      }
      case 5 -> {
        requireCount(n, 4, "new constitution");
        yield new LedgerGovernanceProjection.NewConstitution(
            readOptionalActionId(r), readOptionalBytes(r), readOptionalAnchor(r));
      }
      case 6 -> {
        requireCount(n, 1, "info action");
        yield new LedgerGovernanceProjection.InfoAction();
      }
      default -> throw new IllegalStateException("unsupported governance action tag " + tag);
    };
  }

  private static long treasuryTotal(List<LedgerGovernanceProjection.Withdrawal> withdrawals) {
    long total = 0;
    for (LedgerGovernanceProjection.Withdrawal withdrawal : withdrawals) {
      total = Math.addExact(total, withdrawal.coin());
    }
    return total;
  }

  private static void writeStringAnchorMap(CborWriter w, Map<String, Anchor> anchors) {
    w.writeMapHeader(anchors.size());
    anchors.forEach((id, anchor) -> w.writeText(id).writeEncoded(encodeAnchor(anchor)));
  }

  private static Map<String, Anchor> readStringAnchorMap(CborReader r, String what) {
    Map<String, Anchor> anchors = new LinkedHashMap<>();
    readMap(r, what, () -> anchors.put(r.readTextString(), readAnchor(r)));
    return anchors;
  }

  private static void writeCredential(CborWriter w, Credential credential) {
    w.writeArrayHeader(2).writeBool(credential.script()).writeBytes(credential.hash());
  }

  private static Credential readCredential(CborReader r) {
    requireArray(r, 2, "credential");
    return new Credential(r.readBool(), readBytes(r));
  }

  private static void writeRegistryCredential(
      CborWriter w, LedgerStateEventProjection.Credential credential) {
    w.writeArrayHeader(2).writeBool(credential.script()).writeBytes(credential.hash());
  }

  private static LedgerStateEventProjection.Credential readRegistryCredential(CborReader r) {
    requireArray(r, 2, "registry credential");
    return new LedgerStateEventProjection.Credential(r.readBool(), readBytes(r));
  }

  private static void writeActionId(CborWriter w, ActionId id) {
    w.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  private static ActionId readActionId(CborReader r) {
    requireArray(r, 2, "gov action id");
    return new ActionId(readBytes(r), Math.toIntExact(r.readUInt()));
  }

  private static void writeVoter(CborWriter w, Voter voter) {
    w.writeArrayHeader(2).writeText(voter.role().name()).writeBytes(voter.hash());
  }

  private static Voter readVoter(CborReader r) {
    requireArray(r, 2, "voter");
    return new Voter(LedgerGovernanceProjection.Role.valueOf(r.readTextString()), readBytes(r));
  }

  private static void writeOptionalActionId(CborWriter w, Optional<ActionId> id) {
    if (id.isEmpty()) {
      w.writeNull();
    } else {
      writeActionId(w, id.get());
    }
  }

  private static Optional<ActionId> readOptionalActionId(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readActionId(r));
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    if (asset.isEmpty()) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static Optional<AssetId> readAsset(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 2, "asset");
    return Optional.of(new AssetId(readBytes(r), readBytes(r)));
  }

  private static void writeOrderDetail(CborWriter w, Optional<DexTrade.OrderDetail> detail) {
    if (detail.isEmpty()) {
      w.writeNull();
      return;
    }
    DexTrade.OrderDetail d = detail.get();
    w.writeArrayHeader(6)
        .writeText(d.orderRef())
        .writeInteger(d.grossInputAmount())
        .writeInteger(d.grossOutputAmount())
        .writeInteger(d.minimumOutputAmount())
        .writeInteger(d.payoutAmount())
        .writeText(d.feeSide());
  }

  private static Optional<DexTrade.OrderDetail> readOrderDetail(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 6, "dex trade order detail");
    return Optional.of(
        new DexTrade.OrderDetail(
            r.readTextString(),
            r.readBigInteger(),
            r.readBigInteger(),
            r.readBigInteger(),
            r.readBigInteger(),
            r.readTextString()));
  }

  private static void writeOptionalAnchor(CborWriter w, Optional<Anchor> anchor) {
    if (anchor.isEmpty()) {
      w.writeNull();
    } else {
      w.writeEncoded(encodeAnchor(anchor.get()));
    }
  }

  private static Optional<Anchor> readOptionalAnchor(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readAnchor(r));
  }

  private static void writeOptionalBytes(CborWriter w, Optional<byte[]> bytes) {
    if (bytes.isEmpty()) {
      w.writeNull();
    } else {
      w.writeBytes(bytes.get());
    }
  }

  private static Optional<byte[]> readOptionalBytes(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readBytes(r));
  }

  private static void writeOptionalUInt(CborWriter w, Optional<Long> value) {
    if (value.isEmpty()) {
      w.writeNull();
    } else {
      w.writeUInt(value.get());
    }
  }

  private static Optional<Long> readOptionalUInt(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(r.readUInt());
  }

  private static void writePoint(CborWriter w, IndexPoint point) {
    if (point == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
    }
  }

  private static IndexPoint readPoint(CborReader r) {
    if (readNullIfPresent(r)) {
      return null;
    }
    requireArray(r, 2, "index point");
    return new IndexPoint(r.readUInt(), readBytes(r));
  }

  private static void writeBytesList(CborWriter w, List<byte[]> values) {
    w.writeArrayHeader(values.size());
    values.forEach(w::writeBytes);
  }

  private static List<byte[]> readBytesList(CborReader r) {
    List<byte[]> values = new ArrayList<>();
    readArray(r, "byte list", () -> values.add(readBytes(r)));
    return values;
  }

  private static byte[] readBytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static boolean readNullIfPresent(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return true;
    }
    return false;
  }

  private static void readArray(CborReader r, String what, ReaderAction action) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    for (long i = 0; i < n; i++) {
      action.read();
    }
  }

  private static void readMap(CborReader r, String what, ReaderAction action) {
    long n = r.readMapHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    for (long i = 0; i < n; i++) {
      action.read();
    }
  }

  private static long requireArray(CborReader r, long expected, String what) {
    long n = r.readArrayHeader();
    requireCount(n, expected, what);
    return n;
  }

  private static void requireCount(long actual, long expected, String what) {
    if (actual != expected) {
      throw new IllegalStateException(
          what + " expected " + expected + " entries but found " + actual);
    }
  }

  private static void requireConsumed(CborReader r) {
    if (!r.hasRemaining()) {
      return;
    }
    throw new IllegalStateException("trailing data in projection snapshot");
  }

  private static void requireSameTip(IndexPoint expected, IndexPoint actual, String name) {
    if (!Objects.equals(expected, actual)) {
      throw new IllegalArgumentException(
          "projection " + name + " tip " + actual + " does not match " + expected);
    }
  }
}
