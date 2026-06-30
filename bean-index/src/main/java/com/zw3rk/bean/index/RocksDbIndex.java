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
package com.zw3rk.bean.index;

import static com.zw3rk.bean.index.IndexCodecs.OUTPUT_REF_KEY_BYTES;
import static com.zw3rk.bean.index.IndexCodecs.assetIdFromKey;
import static com.zw3rk.bean.index.IndexCodecs.assetKey;
import static com.zw3rk.bean.index.IndexCodecs.credKey;
import static com.zw3rk.bean.index.IndexCodecs.decodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.decodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.decodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.encodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.encodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeScript;
import static com.zw3rk.bean.index.IndexCodecs.encodeTxRecord;
import static com.zw3rk.bean.index.IndexCodecs.readLong;
import static com.zw3rk.bean.index.IndexCodecs.refFromKey;
import static com.zw3rk.bean.index.IndexCodecs.refKey;
import static com.zw3rk.bean.index.IndexCodecs.slotKey;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.QueryIndex.AccountUpdate;
import com.zw3rk.bean.index.QueryIndex.BlockProtoCount;
import com.zw3rk.bean.index.QueryIndex.MintEvent;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

/**
 * Persistent RocksDB-backed {@link LiveIndex}. It consumes the same {@link IndexMutation} stream as
 * {@link InMemoryIndex} and {@link OffHeapIndex}; only the storage representation differs.
 */
public final class RocksDbIndex implements LiveIndex, AutoCloseable {

  // 2: + mintHistory CF (asset_history, WS-3); 3: + accountUpdates CF (account_updates, increment C);
  // 4: + bySlot CF (tx_outs_epoch, increment E); 5: + blockProto CF (epoch_block_protocols, increment D)
  public static final int SCHEMA_VERSION = 5;

  private static final byte[] EMPTY = new byte[0];
  private static final byte[] META_SCHEMA = utf8("schema");
  private static final byte[] META_BACKEND = utf8("backend");
  private static final byte[] META_TIP = utf8("tip");
  private static final byte[] META_MAX_ROLLBACK_DEPTH = utf8("maxRollbackDepth");
  private static final byte[] META_ROLLBACK_ORDER_HEAD = utf8("rollbackOrderHead");
  private static final byte[] META_ROLLBACK_ORDER_NEXT = utf8("rollbackOrderNext");
  private static final byte[] META_ROLLBACK_ORDER_COUNT = utf8("rollbackOrderCount");
  private static final byte[] META_ROLLBACK_ORDER_PREFIX = utf8("rollbackOrder:");
  private static final byte[] BACKEND_NAME = utf8("rocksdb");

  private enum Cf {
    META("meta"),
    MATCHES("matches"),
    SPENT_AT("spentAt"),
    BY_ADDRESS("byAddress"),
    BY_PAYMENT_CRED("byPaymentCred"),
    BY_STAKE_CRED("byStakeCred"),
    BY_ASSET("byAsset"),
    BY_POLICY("byPolicy"),
    BY_CREATING_TX("byCreatingTx"),
    BY_SPENDING_TX("bySpendingTx"),
    TX_BY_ID("txById"),
    DATUM_BY_HASH("datumByHash"),
    SCRIPT_BY_HASH("scriptByHash"),
    METADATA_BY_SLOT("metadataBySlot"),
    ASSET_SUPPLY("assetSupply"),
    ASSET_FIRST_MINT("assetFirstMint"),
    MINT_HISTORY("mintHistory"),
    ACCOUNT_UPDATES("accountUpdates"),
    BY_SLOT("bySlot"),
    BLOCK_PROTO("blockProto"),
    ROLLBACK_JOURNAL("rollbackJournal");

    private final byte[] name;

    Cf(String name) {
      this.name = utf8(name);
    }
  }

  private final Path dir;
  private final int maxRollbackDepth;
  private final DBOptions dbOptions;
  private final ColumnFamilyOptions cfOptions;
  private final WriteOptions writeOptions;
  private final List<ColumnFamilyHandle> handles;
  private final Map<Cf, ColumnFamilyHandle> cf = new EnumMap<>(Cf.class);
  private final RocksDB db;
  private IndexPoint tip;
  private long rollbackOrderHead;
  private long rollbackOrderNext;
  private int rollbackOrderCount;

  public static RocksDbIndex open(Path dir) throws IOException {
    return open(dir, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public static RocksDbIndex open(Path dir, int maxRollbackDepth) throws IOException {
    return new RocksDbIndex(dir, maxRollbackDepth);
  }

  private RocksDbIndex(Path dir, int maxRollbackDepth) throws IOException {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.dir = dir;
    this.maxRollbackDepth = maxRollbackDepth;
    Files.createDirectories(dir);
    RocksDB.loadLibrary();
    this.dbOptions = new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true);
    this.cfOptions = new ColumnFamilyOptions();
    this.writeOptions = new WriteOptions();
    this.handles = new ArrayList<>(Cf.values().length + 1);
    RocksDB opened = null;
    try {
      List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(Cf.values().length + 1);
      descriptors.add(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions));
      for (Cf c : Cf.values()) {
        descriptors.add(new ColumnFamilyDescriptor(c.name, cfOptions));
      }
      opened = RocksDB.open(dbOptions, dir.toString(), descriptors, handles);
      this.db = opened;
      for (int i = 0; i < Cf.values().length; i++) {
        cf.put(Cf.values()[i], handles.get(i + 1));
      }
      initializeMetadata();
    } catch (RocksDBException | IOException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      writeOptions.close();
      cfOptions.close();
      dbOptions.close();
      throw new IOException("failed to open RocksDB index at " + dir, e);
    } catch (RuntimeException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      writeOptions.close();
      cfOptions.close();
      dbOptions.close();
      throw e;
    }
  }

  private void initializeMetadata() throws RocksDBException, IOException {
    byte[] schema = get(Cf.META, META_SCHEMA);
    if (schema == null) {
      try (WriteBatch batch = new WriteBatch()) {
        batch.put(handle(Cf.META), META_SCHEMA, intBytes(SCHEMA_VERSION));
        batch.put(handle(Cf.META), META_BACKEND, BACKEND_NAME);
        batch.put(handle(Cf.META), META_MAX_ROLLBACK_DEPTH, intBytes(maxRollbackDepth));
        putRollbackOrderMetadata(batch, 0L, 0L, 0);
        db.write(writeOptions, batch);
      }
      tip = null;
      rollbackOrderHead = 0L;
      rollbackOrderNext = 0L;
      rollbackOrderCount = 0;
      return;
    }
    int version = ByteBuffer.wrap(schema).getInt();
    if (version != SCHEMA_VERSION) {
      throw new IllegalStateException("unsupported RocksDB index schema " + version + " at " + dir);
    }
    byte[] backend = get(Cf.META, META_BACKEND);
    if (backend == null || !java.util.Arrays.equals(backend, BACKEND_NAME)) {
      throw new IllegalStateException(
          "RocksDB index backend marker is missing or invalid at " + dir);
    }
    byte[] configuredDepth = get(Cf.META, META_MAX_ROLLBACK_DEPTH);
    if (configuredDepth != null && ByteBuffer.wrap(configuredDepth).getInt() != maxRollbackDepth) {
      throw new IllegalStateException("RocksDB rollback-depth mismatch at " + dir);
    }
    tip = decodeNullablePoint(get(Cf.META, META_TIP));
    if (tip != null && get(Cf.ROLLBACK_JOURNAL, pointKey(tip)) == null) {
      throw new IllegalStateException("RocksDB rollback journal missing current tip " + tip);
    }
    initializeRollbackOrderMetadata();
  }

  @Override
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: block " + block.point() + " is not after tip " + tip);
    }
    try {
      BlockUndo undo = new BlockUndo(tip);
      RollbackOrderState newOrder;
      try (WriteBatch batch = new WriteBatch()) {
        for (IndexMutation mutation : BlockProjector.project(block)) {
          applyMutation(batch, undo, mutation);
        }
        byte[] journalKey = pointKey(block.point());
        batch.put(handle(Cf.ROLLBACK_JOURNAL), journalKey, encodeUndo(undo));
        batch.put(handle(Cf.META), META_TIP, encodeNullablePoint(block.point()));
        newOrder = appendRollbackOrder(batch, journalKey);
        db.write(writeOptions, batch);
      }
      tip = block.point();
      setRollbackOrder(newOrder);
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to apply block to RocksDB index", e);
    }
  }

  private void applyMutation(WriteBatch batch, BlockUndo undo, IndexMutation mutation)
      throws RocksDBException {
    switch (mutation) {
      case IndexMutation.PutTx m ->
          put(batch, undo, Cf.TX_BY_ID, m.txId(), encodeTxRecord(m.record()));
      case IndexMutation.PutMetadata m ->
          put(
              batch,
              undo,
              Cf.METADATA_BY_SLOT,
              metadataKey(m.slot(), m.entry()),
              encodeMetadata(m.entry()));
      case IndexMutation.PutDatum m ->
          putIfAbsent(batch, undo, Cf.DATUM_BY_HASH, m.hash(), m.datum());
      case IndexMutation.PutScript m ->
          putIfAbsent(batch, undo, Cf.SCRIPT_BY_HASH, m.hash(), encodeScript(m.entry()));
      case IndexMutation.CreateOutput m -> createOutput(batch, undo, m.match());
      case IndexMutation.SpendOutput m ->
          spendOutput(
              batch, undo, m.ref(), m.point(), m.spendingTxId(), m.inputIndex(), m.redeemer());
      case IndexMutation.ApplyMint m ->
          applyMint(batch, undo, m.asset(), m.quantity(), m.slot(), m.txId());
      case IndexMutation.PutAccountUpdate m ->
          put(
              batch,
              undo,
              Cf.ACCOUNT_UPDATES,
              accountUpdateKey(m.stake(), m.slot(), m.txId(), m.type()),
              encodeAccountUpdate(new AccountUpdate(m.type(), m.slot(), m.txId(), m.target())));
      case IndexMutation.PutBlockProtocol m ->
          put(batch, undo, Cf.BLOCK_PROTO, slotKey(m.slot()), IndexCodecs.protoValue(m.major(), m.minor()));
    }
  }

  private void createOutput(WriteBatch batch, BlockUndo undo, Match match) throws RocksDBException {
    OutputRef ref = match.ref();
    byte[] rk = refKey(ref);
    putAssumingAbsent(batch, undo, Cf.MATCHES, rk, MatchCodec.encode(match));
    addSecondary(batch, undo, Cf.BY_SLOT, IndexCodecs.slotRefKey(match.createdAt().slot(), ref));
    addSecondary(batch, undo, Cf.BY_CREATING_TX, fixedKey(ref.txId(), rk));
    addSecondary(batch, undo, Cf.BY_ADDRESS, variableKey(match.address(), rk));
    Credential pay = Addresses.paymentCredentialOf(match.address());
    if (pay != null) {
      addSecondary(batch, undo, Cf.BY_PAYMENT_CRED, variableKey(credKey(pay), rk));
    }
    Credential stake = Addresses.stakeCredentialOf(match.address());
    if (stake != null) {
      addSecondary(batch, undo, Cf.BY_STAKE_CRED, variableKey(credKey(stake), rk));
    }
    for (AssetId asset : match.assets().quantities().keySet()) {
      addSecondary(batch, undo, Cf.BY_ASSET, variableKey(assetKey(asset), rk));
      addSecondary(batch, undo, Cf.BY_POLICY, fixedKey(asset.policyId(), rk));
    }
  }

  private void spendOutput(
      WriteBatch batch,
      BlockUndo undo,
      OutputRef ref,
      IndexPoint point,
      byte[] spendingTxId,
      int inputIndex,
      byte[] redeemer)
      throws RocksDBException {
    byte[] rk = refKey(ref);
    if (get(Cf.MATCHES, rk) == null || get(Cf.SPENT_AT, rk) != null) {
      return;
    }
    byte[] spend =
        MatchCodec.encodeSpend(new Match.Spend(point, spendingTxId, inputIndex, redeemer));
    putAssumingAbsent(batch, undo, Cf.SPENT_AT, rk, spend);
    addSecondary(batch, undo, Cf.BY_SPENDING_TX, fixedKey(spendingTxId, rk));
  }

  private void applyMint(
      WriteBatch batch, BlockUndo undo, AssetId asset, BigInteger qty, long slot, byte[] txId)
      throws RocksDBException {
    byte[] key = assetKey(asset);
    byte[] before = get(Cf.ASSET_SUPPLY, key);
    BigInteger current = before == null ? BigInteger.ZERO : new BigInteger(before);
    put(batch, undo, Cf.ASSET_SUPPLY, key, current.add(qty).toByteArray());
    if (qty.signum() > 0 && get(Cf.ASSET_FIRST_MINT, key) == null) {
      putAssumingAbsent(batch, undo, Cf.ASSET_FIRST_MINT, key, slotKey(slot));
    }
    // Per-event mint history: keyed by length-prefixed assetKey ++ slot ++ txId (unique per event).
    put(
        batch,
        undo,
        Cf.MINT_HISTORY,
        mintHistoryKey(asset, slot, txId),
        encodeMintEvent(new MintEvent(slot, txId, qty)));
  }

  private void putIfAbsent(WriteBatch batch, BlockUndo undo, Cf c, byte[] key, byte[] value)
      throws RocksDBException {
    if (get(c, key) == null) {
      putAssumingAbsent(batch, undo, c, key, value);
    }
  }

  private void putAssumingAbsent(WriteBatch batch, BlockUndo undo, Cf c, byte[] key, byte[] value)
      throws RocksDBException {
    undo.add(new UndoOp(c, key, null));
    batch.put(handle(c), key, value);
  }

  private void put(WriteBatch batch, BlockUndo undo, Cf c, byte[] key, byte[] value)
      throws RocksDBException {
    undo.add(new UndoOp(c, key, get(c, key)));
    batch.put(handle(c), key, value);
  }

  private void addSecondary(WriteBatch batch, BlockUndo undo, Cf c, byte[] key)
      throws RocksDBException {
    putAssumingAbsent(batch, undo, c, key, EMPTY);
  }

  @Override
  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    try {
      while (tip != null && tip.compareTo(target) > 0) {
        rollbackTipOnce();
      }
      if (!target.equals(tip)) {
        throw new IllegalArgumentException(
            "cannot roll back to "
                + target
                + ": not in retained RocksDB history (tip now "
                + tip
                + ")");
      }
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to roll back RocksDB index", e);
    }
  }

  @Override
  public void rollbackToOrigin() {
    try {
      while (tip != null) {
        rollbackTipOnce();
      }
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to roll back RocksDB index to origin", e);
    }
  }

  private void rollbackTipOnce() throws RocksDBException, IOException {
    byte[] tipKey = pointKey(tip);
    byte[] orderKey = requireRollbackOrderTail(tipKey);
    byte[] journal = get(Cf.ROLLBACK_JOURNAL, tipKey);
    if (journal == null) {
      throw new IllegalArgumentException(
          "cannot roll back below retained RocksDB history: missing journal for " + tip);
    }
    BlockUndo undo = decodeUndo(journal);
    RollbackOrderState newOrder = removeRollbackOrderTail();
    try (WriteBatch batch = new WriteBatch()) {
      List<UndoOp> ops = undo.ops();
      for (int i = ops.size() - 1; i >= 0; i--) {
        UndoOp op = ops.get(i);
        if (op.previousValue() == null) {
          batch.delete(handle(op.cf()), op.key());
        } else {
          batch.put(handle(op.cf()), op.key(), op.previousValue());
        }
      }
      batch.delete(handle(Cf.ROLLBACK_JOURNAL), tipKey);
      batch.delete(handle(Cf.META), orderKey);
      batch.put(handle(Cf.META), META_TIP, encodeNullablePoint(undo.previousTip()));
      putRollbackOrderMetadata(batch, newOrder);
      db.write(writeOptions, batch);
    }
    tip = undo.previousTip();
    setRollbackOrder(newOrder);
  }

  private void initializeRollbackOrderMetadata() throws RocksDBException, IOException {
    byte[] headBytes = get(Cf.META, META_ROLLBACK_ORDER_HEAD);
    byte[] nextBytes = get(Cf.META, META_ROLLBACK_ORDER_NEXT);
    byte[] countBytes = get(Cf.META, META_ROLLBACK_ORDER_COUNT);
    if (headBytes == null || nextBytes == null || countBytes == null) {
      rebuildRollbackOrderMetadata();
      return;
    }

    long head = decodeMetaLong(headBytes, "rollback order head");
    long next = decodeMetaLong(nextBytes, "rollback order next");
    int count = decodeMetaInt(countBytes, "rollback order count");
    if (head < 0 || next < head || count < 0 || count > maxRollbackDepth || next - head != count) {
      rebuildRollbackOrderMetadata();
      return;
    }
    if (tip == null) {
      if (count != 0) {
        rebuildRollbackOrderMetadata();
        return;
      }
    } else if (count == 0 || !rollbackOrderTailMatches(next, pointKey(tip))) {
      rebuildRollbackOrderMetadata();
      return;
    }

    rollbackOrderHead = head;
    rollbackOrderNext = next;
    rollbackOrderCount = count;
  }

  private void rebuildRollbackOrderMetadata() throws RocksDBException, IOException {
    Deque<byte[]> orderedKeys = new ArrayDeque<>();
    IndexPoint cursor = tip;
    while (cursor != null && orderedKeys.size() < maxRollbackDepth) {
      byte[] key = pointKey(cursor);
      byte[] journal = get(Cf.ROLLBACK_JOURNAL, key);
      if (journal == null) {
        break;
      }
      orderedKeys.addFirst(key);
      cursor = decodeUndo(journal).previousTip();
    }

    try (WriteBatch batch = new WriteBatch()) {
      deleteRollbackOrderMetadata(batch);
      long seq = 0L;
      for (byte[] key : orderedKeys) {
        batch.put(handle(Cf.META), rollbackOrderKey(seq++), key);
      }
      putRollbackOrderMetadata(batch, 0L, seq, orderedKeys.size());
      db.write(writeOptions, batch);
      rollbackOrderHead = 0L;
      rollbackOrderNext = seq;
      rollbackOrderCount = orderedKeys.size();
    }
  }

  private void deleteRollbackOrderMetadata(WriteBatch batch) throws RocksDBException {
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_HEAD);
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_NEXT);
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_COUNT);
    try (RocksIterator it = db.newIterator(handle(Cf.META))) {
      for (it.seek(META_ROLLBACK_ORDER_PREFIX);
          it.isValid() && startsWith(it.key(), META_ROLLBACK_ORDER_PREFIX);
          it.next()) {
        batch.delete(handle(Cf.META), it.key());
      }
      it.status();
    }
  }

  private RollbackOrderState appendRollbackOrder(WriteBatch batch, byte[] journalKey)
      throws RocksDBException {
    long head = rollbackOrderHead;
    long next = rollbackOrderNext + 1L;
    int count = rollbackOrderCount + 1;
    batch.put(handle(Cf.META), rollbackOrderKey(rollbackOrderNext), journalKey);

    if (count > maxRollbackDepth) {
      byte[] expiredOrderKey = rollbackOrderKey(head);
      byte[] expiredJournalKey = get(Cf.META, expiredOrderKey);
      if (expiredJournalKey != null) {
        batch.delete(handle(Cf.ROLLBACK_JOURNAL), expiredJournalKey);
      }
      batch.delete(handle(Cf.META), expiredOrderKey);
      head++;
      count--;
    }

    RollbackOrderState state = new RollbackOrderState(head, next, count);
    putRollbackOrderMetadata(batch, state);
    return state;
  }

  private byte[] requireRollbackOrderTail(byte[] expectedTipKey) throws RocksDBException {
    if (rollbackOrderCount <= 0) {
      throw new IllegalArgumentException(
          "cannot roll back below retained RocksDB history: no retained rollback order for " + tip);
    }
    long tail = rollbackOrderNext - 1L;
    byte[] orderKey = rollbackOrderKey(tail);
    byte[] actualTipKey = get(Cf.META, orderKey);
    if (actualTipKey == null || !Arrays.equals(actualTipKey, expectedTipKey)) {
      throw new IllegalStateException("RocksDB rollback order metadata is inconsistent for " + tip);
    }
    return orderKey;
  }

  private RollbackOrderState removeRollbackOrderTail() {
    long next = rollbackOrderNext - 1L;
    int count = rollbackOrderCount - 1;
    long head = count == 0 ? next : rollbackOrderHead;
    return new RollbackOrderState(head, next, count);
  }

  private boolean rollbackOrderTailMatches(long next, byte[] expectedTipKey)
      throws RocksDBException {
    byte[] actualTipKey = get(Cf.META, rollbackOrderKey(next - 1L));
    return actualTipKey != null && Arrays.equals(actualTipKey, expectedTipKey);
  }

  private void putRollbackOrderMetadata(WriteBatch batch, RollbackOrderState state)
      throws RocksDBException {
    putRollbackOrderMetadata(batch, state.head(), state.next(), state.count());
  }

  private void putRollbackOrderMetadata(WriteBatch batch, long head, long next, int count)
      throws RocksDBException {
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_HEAD, longBytes(head));
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_NEXT, longBytes(next));
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_COUNT, intBytes(count));
  }

  private void setRollbackOrder(RollbackOrderState state) {
    rollbackOrderHead = state.head();
    rollbackOrderNext = state.next();
    rollbackOrderCount = state.count();
  }

  @Override
  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  @Override
  public int matchCount() {
    return scanValues(Cf.MATCHES).size();
  }

  @Override
  public Optional<Match> getMatch(OutputRef ref) {
    byte[] rk = refKey(ref);
    try {
      byte[] create = get(Cf.MATCHES, rk);
      return create == null ? Optional.empty() : Optional.of(decodeMatch(rk, create));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB match", e);
    }
  }

  private Match decodeMatch(byte[] rk, byte[] create) throws RocksDBException {
    Match match = MatchCodec.decode(create);
    byte[] spend = get(Cf.SPENT_AT, rk);
    return spend == null ? match : match.withSpend(MatchCodec.decodeSpend(spend));
  }

  @Override
  public List<Match> matchesByAddress(byte[] address) {
    return resolve(scanCompositeRefs(Cf.BY_ADDRESS, variablePrefix(address)));
  }

  @Override
  public List<Match> matchesByPaymentCredential(Credential cred) {
    return resolve(scanCompositeRefs(Cf.BY_PAYMENT_CRED, variablePrefix(credKey(cred))));
  }

  @Override
  public List<Match> matchesByStakeCredential(Credential cred) {
    return resolve(scanCompositeRefs(Cf.BY_STAKE_CRED, variablePrefix(credKey(cred))));
  }

  @Override
  public List<Match> matchesByAsset(AssetId asset) {
    return resolve(scanCompositeRefs(Cf.BY_ASSET, variablePrefix(assetKey(asset))));
  }

  @Override
  public List<Match> matchesByPolicy(byte[] policyId) {
    return resolve(scanCompositeRefs(Cf.BY_POLICY, policyId));
  }

  @Override
  public List<Match> createdBy(byte[] txId) {
    return resolve(scanCompositeRefs(Cf.BY_CREATING_TX, txId));
  }

  @Override
  public List<Match> spentBy(byte[] txId) {
    return resolve(scanCompositeRefs(Cf.BY_SPENDING_TX, txId));
  }

  @Override
  public Optional<byte[]> datum(byte[] hash) {
    try {
      return Optional.ofNullable(get(Cf.DATUM_BY_HASH, hash));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB datum", e);
    }
  }

  @Override
  public Optional<ScriptEntry> script(byte[] hash) {
    try {
      byte[] bytes = get(Cf.SCRIPT_BY_HASH, hash);
      return bytes == null ? Optional.empty() : Optional.of(IndexCodecs.decodeScript(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB script", e);
    }
  }

  @Override
  public List<MetadataEntry> metadata(long slot) {
    List<MetadataEntry> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.METADATA_BY_SLOT, slotKey(slot))) {
      out.add(decodeMetadata(value));
    }
    return out;
  }

  @Override
  public List<MintEvent> assetMintHistory(AssetId asset) {
    List<MintEvent> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.MINT_HISTORY, variablePrefix(assetKey(asset)))) {
      out.add(decodeMintEvent(value));
    }
    out.sort(Comparator.comparingLong(MintEvent::slot));
    return out;
  }

  @Override
  public List<AccountUpdate> accountUpdates(Credential stake) {
    List<AccountUpdate> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.ACCOUNT_UPDATES, variablePrefix(credKey(stake)))) {
      out.add(decodeAccountUpdate(value));
    }
    out.sort(Comparator.comparingLong(AccountUpdate::slot));
    return out;
  }

  @Override
  public List<Match> outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit) {
    // Range-scan BY_SLOT (keys = slotRefKey, sorted by slot then ref); resolve in iteration order
    // (NOT resolve(), which re-sorts by MATCH_ORDER and would break the (slot, ref) page order).
    List<Match> out = new ArrayList<>();
    byte[] start = after != null ? after : slotKey(fromSlot);
    try (RocksIterator it = db.newIterator(handle(Cf.BY_SLOT))) {
      for (it.seek(start); it.isValid() && out.size() < limit; it.next()) {
        byte[] k = it.key();
        long slot = readLong(k, 0);
        if (slot < fromSlot) {
          continue;
        }
        if (slot >= toSlot) {
          break;
        }
        if (after != null && java.util.Arrays.compareUnsigned(k, after) <= 0) {
          continue;
        }
        getMatch(IndexCodecs.refFromSlotRefKey(k)).ifPresent(out::add);
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to range-scan BY_SLOT", e);
    }
    return out;
  }

  @Override
  public List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    java.util.Map<Long, long[]> counts = new java.util.TreeMap<>();
    try (RocksIterator it = db.newIterator(handle(Cf.BLOCK_PROTO))) {
      for (it.seek(slotKey(fromSlot)); it.isValid(); it.next()) {
        if (readLong(it.key(), 0) >= toSlot) {
          break;
        }
        int major = IndexCodecs.protoMajor(it.value());
        int minor = IndexCodecs.protoMinor(it.value());
        counts.computeIfAbsent((((long) major) << 32) | (minor & 0xffffffffL), k -> new long[1])[0]++;
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to range-scan BLOCK_PROTO", e);
    }
    List<BlockProtoCount> out = new ArrayList<>();
    counts.forEach(
        (packed, cnt) ->
            out.add(new BlockProtoCount((int) (packed >> 32), (int) (long) packed, cnt[0])));
    return out;
  }

  @Override
  public void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {
    for (byte[] value : scanValues(Cf.METADATA_BY_SLOT)) {
      consumer.accept(decodeMetadata(value));
    }
  }

  @Override
  public Optional<TxRecord> tx(byte[] txId) {
    try {
      byte[] bytes = get(Cf.TX_BY_ID, txId);
      return bytes == null ? Optional.empty() : Optional.of(IndexCodecs.decodeTxRecord(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB transaction record", e);
    }
  }

  @Override
  public BigInteger assetSupply(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_SUPPLY, assetKey(asset));
      return bytes == null ? BigInteger.ZERO : new BigInteger(bytes);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB asset supply", e);
    }
  }

  @Override
  public OptionalLong assetFirstMintSlot(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_FIRST_MINT, assetKey(asset));
      return bytes == null ? OptionalLong.empty() : OptionalLong.of(readLong(bytes, 0));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB first mint", e);
    }
  }

  @Override
  public List<AssetId> mintedAssets() {
    List<AssetId> out = new ArrayList<>();
    try (RocksIterator it = db.newIterator(handle(Cf.ASSET_SUPPLY))) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        out.add(assetIdFromKey(it.key()));
      }
      it.status();
      return out;
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB minted assets", e);
    }
  }

  @Override
  public List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return pageDistinctVariableKeys(Cf.BY_ADDRESS, after, limit);
  }

  @Override
  public List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return pageDistinctVariableKeys(Cf.BY_STAKE_CRED, after, limit);
  }

  /**
   * One sorted page of distinct {@code variableKey([len][orig][rk])} prefixes, &gt; {@code after}.
   * The CF order is length-prefixed, not lexicographic on {@code orig}, so to return the canonical
   * (lexicographic-on-orig) page this collects the distinct prefixes into a sorted set then takes the
   * page. <b>Not mainnet-scale</b> (the set holds every distinct key) — RocksDb is the optional
   * follow-on backend (ADR-0023); the production OffHeap path streams instead.
   */
  private List<byte[]> pageDistinctVariableKeys(Cf c, byte[] after, int limit) {
    java.util.TreeSet<byte[]> distinct = new java.util.TreeSet<>(java.util.Arrays::compareUnsigned);
    try (RocksIterator it = db.newIterator(handle(c))) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        byte[] orig = originalFromVariableKey(it.key());
        if (after == null || java.util.Arrays.compareUnsigned(orig, after) > 0) {
          distinct.add(orig);
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to page RocksDB distinct keys", e);
    }
    return distinct.stream().limit(limit).toList();
  }

  /** Recover {@code orig} from a {@code variableKey} = {@code [len:4][orig:len][rk]}. */
  private static byte[] originalFromVariableKey(byte[] key) {
    int len = ByteBuffer.wrap(key, 0, Integer.BYTES).getInt();
    return java.util.Arrays.copyOfRange(key, Integer.BYTES, Integer.BYTES + len);
  }

  @Override
  public List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    try (RocksIterator it = db.newIterator(handle(Cf.MATCHES))) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        out.add(decodeMatch(it.key(), it.value()));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB matches", e);
    }
    out.sort(MATCH_ORDER);
    return out;
  }

  private List<Match> resolve(List<OutputRef> refs) {
    if (refs.isEmpty()) {
      return List.of();
    }
    List<Match> out = new ArrayList<>(refs.size());
    for (OutputRef ref : refs) {
      getMatch(ref).ifPresent(out::add);
    }
    out.sort(MATCH_ORDER);
    return out;
  }

  private List<OutputRef> scanCompositeRefs(Cf c, byte[] prefix) {
    List<OutputRef> refs = new ArrayList<>();
    try (RocksIterator it = db.newIterator(handle(c))) {
      for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
        byte[] key = it.key();
        refs.add(
            refFromKey(
                java.util.Arrays.copyOfRange(key, key.length - OUTPUT_REF_KEY_BYTES, key.length)));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB secondary index " + c, e);
    }
    return refs;
  }

  private List<byte[]> scanValues(Cf c) {
    return scanValues(c, null);
  }

  private List<byte[]> scanValues(Cf c, byte[] prefix) {
    List<byte[]> values = new ArrayList<>();
    try (RocksIterator it = db.newIterator(handle(c))) {
      if (prefix == null) {
        for (it.seekToFirst(); it.isValid(); it.next()) {
          values.add(it.value());
        }
      } else {
        for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
          values.add(it.value());
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB column family " + c, e);
    }
    return values;
  }

  private byte[] get(Cf c, byte[] key) throws RocksDBException {
    return db.get(handle(c), key);
  }

  private ColumnFamilyHandle handle(Cf c) {
    return cf.get(c);
  }

  /** Mint-history multimap key: length-prefixed assetKey ++ slot ++ txId (unique + ordered). */
  private static byte[] mintHistoryKey(AssetId asset, long slot, byte[] txId) {
    byte[] prefix = variablePrefix(assetKey(asset));
    return ByteBuffer.allocate(prefix.length + Long.BYTES + txId.length)
        .put(prefix)
        .putLong(slot)
        .put(txId)
        .array();
  }

  /** Account-update key: length-prefixed credKey ++ slot ++ txId ++ type (type disambiguates RegDeleg). */
  private static byte[] accountUpdateKey(Credential stake, long slot, byte[] txId, byte type) {
    byte[] prefix = variablePrefix(credKey(stake));
    return ByteBuffer.allocate(prefix.length + Long.BYTES + txId.length + 1)
        .put(prefix)
        .putLong(slot)
        .put(txId)
        .put(type)
        .array();
  }

  private static byte[] metadataKey(long slot, MetadataEntry entry) {
    byte[] tx = entry.txId().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(Long.BYTES + tx.length).putLong(slot).put(tx).array();
  }

  private static byte[] fixedKey(byte[] prefix, byte[] rk) {
    byte[] key = new byte[prefix.length + rk.length];
    System.arraycopy(prefix, 0, key, 0, prefix.length);
    System.arraycopy(rk, 0, key, prefix.length, rk.length);
    return key;
  }

  private static byte[] variablePrefix(byte[] prefix) {
    return ByteBuffer.allocate(Integer.BYTES + prefix.length)
        .putInt(prefix.length)
        .put(prefix)
        .array();
  }

  private static byte[] variableKey(byte[] prefix, byte[] rk) {
    byte[] p = variablePrefix(prefix);
    return fixedKey(p, rk);
  }

  private static byte[] pointKey(IndexPoint point) {
    return ByteBuffer.allocate(Long.BYTES + IndexPoint.HASH_LEN)
        .putLong(point.slot())
        .put(point.hash())
        .array();
  }

  private static byte[] rollbackOrderKey(long sequence) {
    return ByteBuffer.allocate(META_ROLLBACK_ORDER_PREFIX.length + Long.BYTES)
        .put(META_ROLLBACK_ORDER_PREFIX)
        .putLong(sequence)
        .array();
  }

  private static byte[] encodeNullablePoint(IndexPoint point) {
    if (point == null) {
      return new byte[] {0};
    }
    return ByteBuffer.allocate(1 + Long.BYTES + Integer.BYTES + IndexPoint.HASH_LEN)
        .put((byte) 1)
        .putLong(point.slot())
        .putInt(IndexPoint.HASH_LEN)
        .put(point.hash())
        .array();
  }

  private static IndexPoint decodeNullablePoint(byte[] bytes) {
    if (bytes == null || bytes.length == 0 || bytes[0] == 0) {
      return null;
    }
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    buf.get();
    long slot = buf.getLong();
    byte[] hash = new byte[buf.getInt()];
    buf.get(hash);
    return new IndexPoint(slot, hash);
  }

  private static byte[] encodeUndo(BlockUndo undo) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeBytes(out, encodeNullablePoint(undo.previousTip()));
      out.writeInt(undo.ops().size());
      for (UndoOp op : undo.ops()) {
        out.writeInt(op.cf().ordinal());
        writeBytes(out, op.key());
        writeBytes(out, op.previousValue());
      }
    }
    return bytes.toByteArray();
  }

  private static BlockUndo decodeUndo(byte[] bytes) throws IOException {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      BlockUndo undo = new BlockUndo(decodeNullablePoint(readBytes(in)));
      int count = in.readInt();
      for (int i = 0; i < count; i++) {
        Cf c = Cf.values()[in.readInt()];
        byte[] key = readBytes(in);
        byte[] value = readBytes(in);
        undo.add(new UndoOp(c, key, value));
      }
      return undo;
    }
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    if (bytes == null) {
      out.writeInt(-1);
    } else {
      out.writeInt(bytes.length);
      out.write(bytes);
    }
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0) {
      return null;
    }
    byte[] bytes = new byte[length];
    in.readFully(bytes);
    return bytes;
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    if (bytes.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private static byte[] intBytes(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
  }

  private static byte[] longBytes(long value) {
    return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  private static int decodeMetaInt(byte[] bytes, String label) {
    if (bytes.length != Integer.BYTES) {
      throw new IllegalStateException(label + " has invalid length " + bytes.length);
    }
    return ByteBuffer.wrap(bytes).getInt();
  }

  private static long decodeMetaLong(byte[] bytes, String label) {
    if (bytes.length != Long.BYTES) {
      throw new IllegalStateException(label + " has invalid length " + bytes.length);
    }
    return ByteBuffer.wrap(bytes).getLong();
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  public void close() {
    closeOpenHandles();
    db.close();
    writeOptions.close();
    cfOptions.close();
    dbOptions.close();
  }

  private void closeOpenHandles() {
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
  }

  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);

  private record UndoOp(Cf cf, byte[] key, byte[] previousValue) {
    private UndoOp {
      key = key.clone();
      previousValue = previousValue == null ? null : previousValue.clone();
    }

    @Override
    public byte[] key() {
      return key.clone();
    }

    @Override
    public byte[] previousValue() {
      return previousValue == null ? null : previousValue.clone();
    }
  }

  private record BlockUndo(IndexPoint previousTip, List<UndoOp> ops) {
    private BlockUndo(IndexPoint previousTip) {
      this(previousTip, new ArrayList<>());
    }

    private void add(UndoOp op) {
      ops.add(op);
    }
  }

  private record RollbackOrderState(long head, long next, int count) {}
}
