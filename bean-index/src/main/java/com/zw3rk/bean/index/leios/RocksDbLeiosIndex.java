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
package com.zw3rk.bean.index.leios;

import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.decodeEb;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.decodeRbCert;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.decodeTxRefs;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.decodeVote;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeDecodeRate;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeEb;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeRbCert;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeStatus;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeTxRefs;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.encodeVote;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.hashFromSlotHashKey;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.intBytes;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.longBytes;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.readInt;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.readLong;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.slotHashKey;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.slotKey;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.startsWith;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.utf8;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.voteByEbKey;
import static com.zw3rk.bean.index.leios.RocksDbLeiosCodecs.voteBySlotKey;

import com.zw3rk.bean.index.IndexPoint;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.FlushOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

/** Persistent Leios object store. It owns a separate RocksDB directory from canonical indexes. */
public final class RocksDbLeiosIndex implements LeiosIndex {

  public static final int SCHEMA_VERSION = 1;

  private static final byte[] EMPTY = new byte[0];
  private static final byte[] BACKEND_NAME = utf8("rocksdb-leios");
  private static final byte[] META_SCHEMA = utf8("schema");
  private static final byte[] META_BACKEND = utf8("backend");
  private static final byte[] META_HIGH_WATER_SLOT = utf8("highWaterSlot");
  private static final byte[] META_EB_COUNT = utf8("ebCount");
  private static final byte[] META_VOTE_COUNT = utf8("voteCount");
  private static final byte[] META_TX_REF_COUNT = utf8("txRefCount");
  private static final byte[] META_DECODE_RATE_COUNT = utf8("decodeRateCount");
  private static final byte[] META_RB_CERT_COUNT = utf8("rbCertCount");
  private static final byte[] STATUS_CURRENT = utf8("current");
  private static final String MARKER_FILE_NAME = "bean-index-leios-rocksdb.properties";

  private final Path dir;
  private final DBOptions dbOptions;
  private final ColumnFamilyOptions cfOptions;
  private final WriteOptions writeOptions;
  private final List<ColumnFamilyHandle> handles;
  private final Map<Cf, ColumnFamilyHandle> cf = new EnumMap<>(Cf.class);
  private final RocksDB db;
  private boolean closed;

  public static RocksDbLeiosIndex open(Path dir) throws IOException {
    return new RocksDbLeiosIndex(dir);
  }

  private RocksDbLeiosIndex(Path dir) throws IOException {
    this.dir = Objects.requireNonNull(dir, "dir");
    prepareLeiosDirectoryMarker(dir);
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
    } catch (RocksDBException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      closeOptions();
      throw new IOException("opening RocksDB Leios index at " + dir, e);
    } catch (RuntimeException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      closeOptions();
      throw e;
    }
  }

  public Path dir() {
    return dir;
  }

  public int schemaVersion() {
    return SCHEMA_VERSION;
  }

  @Override
  public synchronized void putEb(LeiosEb eb) {
    Objects.requireNonNull(eb, "eb");
    write(
        batch -> {
          byte[] hash = eb.ebHash();
          if (get(Cf.EB_BY_HASH, hash) != null) {
            return;
          }
          batch.put(handle(Cf.EB_BY_HASH), hash, encodeEb(eb));
          batch.put(handle(Cf.EB_BY_SLOT), slotHashKey(eb.slot(), hash), EMPTY);
          increment(batch, META_EB_COUNT, 1);
          updateHighWater(batch, eb.slot());
        });
  }

  @Override
  public synchronized void putVotes(Collection<LeiosVote> votes) {
    Objects.requireNonNull(votes, "votes");
    write(
        batch -> {
          Set<HashKey> seen = new HashSet<>();
          long inserted = 0;
          long maxSlot = -1;
          for (LeiosVote vote : votes) {
            Objects.requireNonNull(vote, "vote");
            maxSlot = Math.max(maxSlot, vote.slot());
            byte[] byEb = voteByEbKey(vote.ebHash(), vote.voter());
            if (!seen.add(HashKey.copyOf(byEb, "voteKey")) || get(Cf.VOTES_BY_EB, byEb) != null) {
              continue;
            }
            byte[] encoded = encodeVote(vote);
            batch.put(handle(Cf.VOTES_BY_EB), byEb, encoded);
            batch.put(
                handle(Cf.VOTES_BY_SLOT),
                voteBySlotKey(vote.slot(), vote.ebHash(), vote.voter()),
                encoded);
            inserted++;
          }
          if (inserted > 0) {
            increment(batch, META_VOTE_COUNT, inserted);
          }
          if (maxSlot >= 0) {
            updateHighWater(batch, maxSlot);
          }
        });
  }

  @Override
  public synchronized void putEbTxs(LeiosEbTxRefs txRefs) {
    Objects.requireNonNull(txRefs, "txRefs");
    write(
        batch -> {
          byte[] hash = txRefs.ebHash();
          if (get(Cf.TX_REFS, hash) != null) {
            return;
          }
          batch.put(handle(Cf.TX_REFS), hash, encodeTxRefs(txRefs));
          increment(batch, META_TX_REF_COUNT, txRefs.size());
        });
  }

  @Override
  public synchronized void putDecodeRate(LeiosDecodeRate decodeRate) {
    Objects.requireNonNull(decodeRate, "decodeRate");
    write(
        batch -> {
          byte[] hash = decodeRate.ebHash();
          if (get(Cf.DECODE_RATES, hash) == null) {
            increment(batch, META_DECODE_RATE_COUNT, 1);
          }
          batch.put(handle(Cf.DECODE_RATES), hash, encodeDecodeRate(decodeRate));
        });
  }

  @Override
  public synchronized void putRbCert(LeiosRbCert cert) {
    Objects.requireNonNull(cert, "cert");
    write(
        batch -> {
          byte[] hash = cert.point().hash();
          byte[] existing = get(Cf.RB_CERT_BY_HASH, hash);
          if (existing == null) {
            increment(batch, META_RB_CERT_COUNT, 1);
          } else {
            LeiosRbCert previous = decodeRbCert(existing);
            batch.delete(handle(Cf.RB_CERT_BY_SLOT), slotHashKey(previous.point()));
          }
          byte[] encoded = encodeRbCert(cert);
          batch.put(handle(Cf.RB_CERT_BY_HASH), hash, encoded);
          batch.put(handle(Cf.RB_CERT_BY_SLOT), slotHashKey(cert.point()), encoded);
          updateHighWater(batch, cert.point().slot());
        });
  }

  @Override
  public synchronized void updateFollowerStatus(LeiosFollowerStatus status) {
    Objects.requireNonNull(status, "status");
    write(
        batch -> {
          batch.put(handle(Cf.STATUS), STATUS_CURRENT, encodeStatus(status));
          updateHighWater(batch, status.highWaterSlot());
        });
  }

  @Override
  public synchronized void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    write(
        batch -> {
          List<LeiosRbCert> rolledBack = new ArrayList<>();
          try (RocksIterator it = db.newIterator(handle(Cf.RB_CERT_BY_SLOT))) {
            for (it.seek(slotKey(target.slot())); it.isValid(); it.next()) {
              LeiosRbCert cert = decodeRbCert(it.value());
              if (shouldRollbackRbCert(cert.point(), target)) {
                rolledBack.add(cert);
              }
            }
            it.status();
          }
          for (LeiosRbCert cert : rolledBack) {
            batch.delete(handle(Cf.RB_CERT_BY_SLOT), slotHashKey(cert.point()));
            batch.delete(handle(Cf.RB_CERT_BY_HASH), cert.point().hash());
          }
          if (!rolledBack.isEmpty()) {
            increment(batch, META_RB_CERT_COUNT, -rolledBack.size());
          }
        });
  }

  @Override
  public synchronized void rollbackToOrigin() {
    write(
        batch -> {
          try (RocksIterator it = db.newIterator(handle(Cf.RB_CERT_BY_SLOT))) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
              LeiosRbCert cert = decodeRbCert(it.value());
              batch.delete(handle(Cf.RB_CERT_BY_SLOT), slotHashKey(cert.point()));
              batch.delete(handle(Cf.RB_CERT_BY_HASH), cert.point().hash());
            }
            it.status();
          }
          batch.put(handle(Cf.META), META_RB_CERT_COUNT, longBytes(0));
        });
  }

  @Override
  public synchronized void pruneBeforeSlot(long slot) {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    write(
        batch -> {
          List<byte[]> expiredEbSlotKeys = new ArrayList<>();
          try (RocksIterator it = db.newIterator(handle(Cf.EB_BY_SLOT))) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
              long ebSlot = readLong(it.key(), 0);
              if (ebSlot >= slot) {
                break;
              }
              expiredEbSlotKeys.add(it.key());
            }
            it.status();
          }

          Set<HashKey> voteKeysToDelete = new HashSet<>();
          List<byte[]> voteSlotKeysToDelete = new ArrayList<>();
          long deletedEbs = 0;
          long deletedTxRefs = 0;
          long deletedDecodeRates = 0;
          for (byte[] ebSlotKey : expiredEbSlotKeys) {
            byte[] ebHash = hashFromSlotHashKey(ebSlotKey);
            batch.delete(handle(Cf.EB_BY_SLOT), ebSlotKey);
            if (get(Cf.EB_BY_HASH, ebHash) != null) {
              batch.delete(handle(Cf.EB_BY_HASH), ebHash);
              deletedEbs++;
            }
            byte[] refs = get(Cf.TX_REFS, ebHash);
            if (refs != null) {
              deletedTxRefs += decodeTxRefs(refs).size();
              batch.delete(handle(Cf.TX_REFS), ebHash);
            }
            if (get(Cf.DECODE_RATES, ebHash) != null) {
              deletedDecodeRates++;
              batch.delete(handle(Cf.DECODE_RATES), ebHash);
            }
            collectVotesByEb(ebHash, voteKeysToDelete, voteSlotKeysToDelete);
          }

          try (RocksIterator it = db.newIterator(handle(Cf.VOTES_BY_SLOT))) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
              long voteSlot = readLong(it.key(), 0);
              if (voteSlot >= slot) {
                break;
              }
              LeiosVote vote = decodeVote(it.value());
              voteSlotKeysToDelete.add(it.key());
              voteKeysToDelete.add(
                  HashKey.copyOf(voteByEbKey(vote.ebHash(), vote.voter()), "voteKey"));
            }
            it.status();
          }

          for (byte[] key : voteSlotKeysToDelete) {
            batch.delete(handle(Cf.VOTES_BY_SLOT), key);
          }
          long deletedVotes = 0;
          for (HashKey key : voteKeysToDelete) {
            byte[] bytes = key.copyBytes();
            if (get(Cf.VOTES_BY_EB, bytes) != null) {
              batch.delete(handle(Cf.VOTES_BY_EB), bytes);
              deletedVotes++;
            }
          }
          if (deletedEbs > 0) {
            increment(batch, META_EB_COUNT, -deletedEbs);
          }
          if (deletedTxRefs > 0) {
            increment(batch, META_TX_REF_COUNT, -deletedTxRefs);
          }
          if (deletedDecodeRates > 0) {
            increment(batch, META_DECODE_RATE_COUNT, -deletedDecodeRates);
          }
          if (deletedVotes > 0) {
            increment(batch, META_VOTE_COUNT, -deletedVotes);
          }
        });
  }

  @Override
  public synchronized Optional<LeiosEb> ebByHash(byte[] ebHash) {
    return readOptional(
        Cf.EB_BY_HASH, LeiosBytes.copyHash32(ebHash, "ebHash"), RocksDbLeiosCodecs::decodeEb);
  }

  @Override
  public synchronized List<LeiosEb> ebsAtSlot(long slot) {
    return ebsInRange(slot, slot);
  }

  @Override
  public synchronized List<LeiosEb> ebsInRange(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    ensureOpen();
    try {
      ArrayList<LeiosEb> out = new ArrayList<>();
      try (RocksIterator it = db.newIterator(handle(Cf.EB_BY_SLOT))) {
        for (it.seek(slotKey(fromSlot)); it.isValid(); it.next()) {
          long slot = readLong(it.key(), 0);
          if (slot > toSlot) {
            break;
          }
          byte[] encoded = get(Cf.EB_BY_HASH, hashFromSlotHashKey(it.key()));
          if (encoded != null) {
            out.add(decodeEb(encoded));
          }
        }
        it.status();
      }
      return List.copyOf(out);
    } catch (RocksDBException e) {
      throw new IllegalStateException("querying Leios EBs in RocksDB", e);
    }
  }

  @Override
  public synchronized List<LeiosVote> votesByEb(byte[] ebHash) {
    ensureOpen();
    byte[] prefix = LeiosBytes.copyHash32(ebHash, "ebHash");
    try {
      ArrayList<LeiosVote> out = new ArrayList<>();
      try (RocksIterator it = db.newIterator(handle(Cf.VOTES_BY_EB))) {
        for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
          out.add(decodeVote(it.value()));
        }
        it.status();
      }
      out.sort(LeiosVote::compareTo);
      return List.copyOf(out);
    } catch (RocksDBException e) {
      throw new IllegalStateException("querying Leios votes in RocksDB", e);
    }
  }

  @Override
  public synchronized List<VoterParticipation> voterParticipation(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    ensureOpen();
    try {
      Map<HashKey, Long> counts = new TreeMap<>();
      try (RocksIterator it = db.newIterator(handle(Cf.VOTES_BY_SLOT))) {
        for (it.seek(slotKey(fromSlot)); it.isValid(); it.next()) {
          long slot = readLong(it.key(), 0);
          if (slot > toSlot) {
            break;
          }
          LeiosVote vote = decodeVote(it.value());
          counts.merge(HashKey.copyOf(vote.voter(), "voter"), 1L, Long::sum);
        }
        it.status();
      }
      ArrayList<VoterParticipation> out = new ArrayList<>(counts.size());
      for (Map.Entry<HashKey, Long> entry : counts.entrySet()) {
        out.add(new VoterParticipation(entry.getKey().copyBytes(), entry.getValue()));
      }
      return List.copyOf(out);
    } catch (RocksDBException e) {
      throw new IllegalStateException("querying Leios voter participation in RocksDB", e);
    }
  }

  @Override
  public synchronized Optional<LeiosEbTxRefs> ebTxRefs(byte[] ebHash) {
    return readOptional(
        Cf.TX_REFS, LeiosBytes.copyHash32(ebHash, "ebHash"), RocksDbLeiosCodecs::decodeTxRefs);
  }

  @Override
  public synchronized Optional<LeiosDecodeRate> decodeRate(byte[] ebHash) {
    return readOptional(
        Cf.DECODE_RATES,
        LeiosBytes.copyHash32(ebHash, "ebHash"),
        RocksDbLeiosCodecs::decodeDecodeRate);
  }

  @Override
  public synchronized Optional<LeiosRbCert> rbCertByBlockHash(byte[] blockHash) {
    return readOptional(
        Cf.RB_CERT_BY_HASH,
        LeiosBytes.copyHash32(blockHash, "blockHash"),
        RocksDbLeiosCodecs::decodeRbCert);
  }

  @Override
  public synchronized List<LeiosRbCert> rbCertsInRange(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    ensureOpen();
    try {
      ArrayList<LeiosRbCert> out = new ArrayList<>();
      try (RocksIterator it = db.newIterator(handle(Cf.RB_CERT_BY_SLOT))) {
        for (it.seek(slotKey(fromSlot)); it.isValid(); it.next()) {
          long slot = readLong(it.key(), 0);
          if (slot > toSlot) {
            break;
          }
          out.add(decodeRbCert(it.value()));
        }
        it.status();
      }
      return List.copyOf(out);
    } catch (RocksDBException e) {
      throw new IllegalStateException("querying Leios RB certs in RocksDB", e);
    }
  }

  @Override
  public synchronized LeiosStats stats() {
    ensureOpen();
    try {
      return new LeiosStats(
          metaLong(META_EB_COUNT),
          metaLong(META_VOTE_COUNT),
          metaLong(META_TX_REF_COUNT),
          metaLong(META_DECODE_RATE_COUNT),
          metaLong(META_RB_CERT_COUNT),
          metaLong(META_HIGH_WATER_SLOT));
    } catch (RocksDBException e) {
      throw new IllegalStateException("reading Leios RocksDB stats", e);
    }
  }

  @Override
  public synchronized LeiosFollowerStatus followerStatus() {
    Optional<LeiosFollowerStatus> status =
        readOptional(Cf.STATUS, STATUS_CURRENT, RocksDbLeiosCodecs::decodeStatus);
    return status.orElse(LeiosFollowerStatus.DISABLED);
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    try {
      db.flushWal(true);
      db.syncWal();
      try (FlushOptions flushOptions = new FlushOptions().setWaitForFlush(true)) {
        flushOptions.setAllowWriteStall(true);
        db.flush(flushOptions, handles);
      }
    } catch (RocksDBException e) {
      failure = new IllegalStateException("failed to finalize RocksDB Leios index", e);
    } finally {
      closeOpenHandles();
      db.close();
      closeOptions();
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void initializeMetadata() throws RocksDBException {
    byte[] schema = get(Cf.META, META_SCHEMA);
    if (schema == null) {
      try (WriteBatch batch = new WriteBatch()) {
        batch.put(handle(Cf.META), META_SCHEMA, intBytes(SCHEMA_VERSION));
        batch.put(handle(Cf.META), META_BACKEND, BACKEND_NAME);
        batch.put(handle(Cf.META), META_HIGH_WATER_SLOT, longBytes(0));
        batch.put(handle(Cf.META), META_EB_COUNT, longBytes(0));
        batch.put(handle(Cf.META), META_VOTE_COUNT, longBytes(0));
        batch.put(handle(Cf.META), META_TX_REF_COUNT, longBytes(0));
        batch.put(handle(Cf.META), META_DECODE_RATE_COUNT, longBytes(0));
        batch.put(handle(Cf.META), META_RB_CERT_COUNT, longBytes(0));
        batch.put(handle(Cf.STATUS), STATUS_CURRENT, encodeStatus(LeiosFollowerStatus.DISABLED));
        db.write(writeOptions, batch);
      }
      return;
    }
    int version = readInt(schema);
    if (version != SCHEMA_VERSION) {
      throw new IllegalStateException(
          "unsupported RocksDB Leios index schema " + version + " at " + dir);
    }
    byte[] backend = get(Cf.META, META_BACKEND);
    if (!java.util.Arrays.equals(BACKEND_NAME, backend)) {
      throw new IllegalStateException(
          "RocksDB Leios backend marker is missing or invalid at " + dir);
    }
  }

  private static void prepareLeiosDirectoryMarker(Path dir) throws IOException {
    Files.createDirectories(dir);
    Path marker = dir.resolve(MARKER_FILE_NAME);
    if (Files.exists(marker)) {
      return;
    }
    try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
      Optional<Path> firstEntry = entries.findFirst();
      if (firstEntry.isPresent()) {
        throw new IllegalArgumentException(
            "refusing to open non-empty directory without Leios RocksDB marker: " + dir);
      }
    }
    Files.writeString(marker, "backend=rocksdb-leios\nschema=" + SCHEMA_VERSION + "\n");
  }

  private void collectVotesByEb(
      byte[] ebHash, Set<HashKey> voteKeysToDelete, List<byte[]> voteSlotKeysToDelete)
      throws RocksDBException {
    byte[] prefix = LeiosBytes.copyHash32(ebHash, "ebHash");
    try (RocksIterator it = db.newIterator(handle(Cf.VOTES_BY_EB))) {
      for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
        LeiosVote vote = decodeVote(it.value());
        voteKeysToDelete.add(HashKey.copyOf(it.key(), "voteKey"));
        voteSlotKeysToDelete.add(voteBySlotKey(vote.slot(), vote.ebHash(), vote.voter()));
      }
      it.status();
    }
  }

  private void updateHighWater(WriteBatch batch, long candidate) throws RocksDBException {
    long before = metaLong(META_HIGH_WATER_SLOT);
    if (candidate > before) {
      batch.put(handle(Cf.META), META_HIGH_WATER_SLOT, longBytes(candidate));
    }
  }

  private void increment(WriteBatch batch, byte[] metaKey, long delta) throws RocksDBException {
    long next = metaLong(metaKey) + delta;
    if (next < 0) {
      throw new IllegalStateException("negative Leios RocksDB counter for " + new String(metaKey));
    }
    batch.put(handle(Cf.META), metaKey, longBytes(next));
  }

  private long metaLong(byte[] metaKey) throws RocksDBException {
    byte[] bytes = get(Cf.META, metaKey);
    return bytes == null ? 0 : readLong(bytes);
  }

  private <T> Optional<T> readOptional(Cf columnFamily, byte[] key, Decoder<T> decoder) {
    ensureOpen();
    try {
      byte[] bytes = get(columnFamily, key);
      return bytes == null ? Optional.empty() : Optional.of(decoder.decode(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("reading RocksDB Leios value", e);
    }
  }

  private void write(RocksWrite write) {
    ensureOpen();
    try (WriteBatch batch = new WriteBatch()) {
      write.apply(batch);
      db.write(writeOptions, batch);
    } catch (RocksDBException e) {
      throw new IllegalStateException("writing RocksDB Leios index", e);
    }
  }

  private byte[] get(Cf columnFamily, byte[] key) throws RocksDBException {
    return db.get(handle(columnFamily), key);
  }

  private ColumnFamilyHandle handle(Cf columnFamily) {
    return cf.get(columnFamily);
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("RocksDB Leios index is closed");
    }
  }

  private void closeOpenHandles() {
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
  }

  private void closeOptions() {
    writeOptions.close();
    cfOptions.close();
    dbOptions.close();
  }

  private static boolean shouldRollbackRbCert(IndexPoint point, IndexPoint target) {
    return point.slot() > target.slot() || (point.slot() == target.slot() && !point.equals(target));
  }

  private enum Cf {
    META("meta"),
    EB_BY_HASH("ebByHash"),
    EB_BY_SLOT("ebBySlot"),
    TX_REFS("txRefsByEb"),
    VOTES_BY_EB("votesByEb"),
    VOTES_BY_SLOT("votesBySlot"),
    DECODE_RATES("decodeRates"),
    RB_CERT_BY_HASH("rbCertByBlockHash"),
    RB_CERT_BY_SLOT("rbCertByPoint"),
    STATUS("status");

    private final byte[] name;

    Cf(String name) {
      this.name = utf8(name);
    }
  }

  @FunctionalInterface
  private interface RocksWrite {
    void apply(WriteBatch batch) throws RocksDBException;
  }

  @FunctionalInterface
  private interface Decoder<T> {
    T decode(byte[] bytes);
  }
}
