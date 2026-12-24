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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Codecs for the two W42 local-state queries, byte-exact to cardano-ledger {@code 9df9f98c} {@code
 * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs}.
 *
 * <ul>
 *   <li>{@code GetLeiosCommittee} result ({@code QueryResultLeiosCommittee}, {@code :1008-1017}):
 *       {@code [current, StrictMaybe future]}. The future uses the list form of {@code StrictMaybe}
 *       ({@code []} / {@code [x]}), not {@code encodeNullStrictMaybe}. A committee is {@code
 *       encCBOR . toList . leiosCommitteeSeats}: a definite array of seats. A seat is {@code
 *       [#6.30([n, d]), StrictMaybe bytes]} and that key is also list-form with no proof of
 *       possession: 96 bytes below W49, 192 bytes (uncompressed) from W49.
 *   <li>{@code GetStakePoolState} result ({@code :551-588}): {@code map<poolId,
 *       QueryResultStakePoolState>}. The value is a 14-field array. {@code BlsKeyState}, metadata,
 *       delegators, retiring and future parameters use {@code encodeNullStrictMaybe} ({@code f6} or
 *       the value itself). Owners and delegators are tag-258 sets. Relays are a definite array of
 *       the relay items ({@code StrictSeq}).
 * </ul>
 *
 * <p>Maps follow ledger {@code encodeMap} (definite at 23 entries or fewer, indefinite above). Sets
 * are tag 258 plus an array under the same 23 threshold (HC84), keys in Haskell {@code Ord}: pool
 * ids and owner hashes unsigned lexicographic, delegator credentials script-before-key. This class
 * is the codec. It does not decide what a missing ledger answers. {@link #EMPTY_COMMITTEE} is the
 * first example in the vendored {@code queryLeiosCommittee.cbor} golden (a real empty set/mark
 * committee), not a stand-in for "bean has not looked".
 */
final class W42StakingQueries {

  /**
   * Empty production answer for {@code queryLeiosCommittee}: current empty, future {@code SJust} of
   * the empty mark committee. {@code queryLeiosCommittee} always sets the future to {@code SJust}
   * ({@code Query.hs:1019-1024}). Bytes {@code 82 80 81 80}, the first example of {@code
   * queryLeiosCommittee.cbor}.
   */
  static final byte[] EMPTY_COMMITTEE =
      new byte[] {(byte) 0x82, (byte) 0x80, (byte) 0x81, (byte) 0x80};

  private static final int LENGTH_THRESHOLD = 23;
  private static final int SET_TAG = 258;

  private static final Comparator<byte[]> UNSIGNED =
      (a, b) -> {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
          int d = (a[i] & 0xff) - (b[i] & 0xff);
          if (d != 0) {
            return d;
          }
        }
        return a.length - b.length;
      };

  private W42StakingQueries() {}

  /**
   * One committee seat: a stake ratio and, when the member has a key, the registered verification
   * bytes — 96 below W49, 192 (uncompressed) from W49.
   */
  record Seat(Ratio weight, byte[] verificationKey, byte[] poolId) {

    Seat {
      verificationKey = verificationKey == null ? null : verificationKey.clone();
      poolId = poolId == null ? null : poolId.clone();
    }

    /** Legacy two-field seat (no pool id): the pre-12.0.0 wire form. */
    Seat(Ratio weight, byte[] verificationKey) {
      this(weight, verificationKey, null);
    }

    @Override
    public byte[] poolId() {
      return poolId == null ? null : poolId.clone();
    }

    @Override
    public byte[] verificationKey() {
      return verificationKey == null ? null : verificationKey.clone();
    }
  }

  /**
   * {@code [current, StrictMaybe future]}. {@code future} empty means {@code SNothing}; {@code
   * Optional.of(List.of())} means {@code SJust} of an empty committee.
   */
  record Committee(List<Seat> current, Optional<List<Seat>> future) {

    Committee {
      current = List.copyOf(current);
      future = future.map(List::copyOf);
    }
  }

  /**
   * {@code BlsKeyState}. Below W49 the ledger keeps the proof: {@code [[pk96, pop48], epoch]}; from
   * W49 (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6226">#6226</a>) it does not: {@code
   * [pk192, epoch]}. A {@code null} {@code possessionProof} is the W49 shape. Null on the wire is
   * {@code SNothing}.
   */
  record BlsKeyState(byte[] publicKey, byte[] possessionProof, BigInteger epoch) {

    BlsKeyState {
      publicKey = publicKey.clone();
      possessionProof = possessionProof == null ? null : possessionProof.clone();
    }

    @Override
    public byte[] publicKey() {
      return publicKey.clone();
    }

    @Override
    public byte[] possessionProof() {
      return possessionProof == null ? null : possessionProof.clone();
    }
  }

  /** {@code PoolMetadata = [url, hash]}. The hash in the golden is whatever length was stored. */
  record PoolMetadata(String url, byte[] hash) {

    PoolMetadata {
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * Future {@code StakePoolParams}: 9 fields, or 10 when a Leios key sits between the VRF hash and
   * the pledge. Relays are the original relay items, re-emitted inside a definite array.
   */
  record FuturePoolParams(
      byte[] poolId,
      byte[] vrf,
      byte[] leiosPublicKey,
      byte[] leiosProof,
      BigInteger pledge,
      BigInteger cost,
      Ratio margin,
      byte[] rewardAccount,
      List<byte[]> owners,
      List<byte[]> relays,
      PoolMetadata metadata) {

    FuturePoolParams {
      poolId = poolId.clone();
      vrf = vrf.clone();
      leiosPublicKey = leiosPublicKey == null ? null : leiosPublicKey.clone();
      leiosProof = leiosProof == null ? null : leiosProof.clone();
      rewardAccount = rewardAccount.clone();
      owners = copyAll(owners);
      relays = copyAll(relays);
    }
  }

  /**
   * One {@code QueryResultStakePoolState}. A null {@code bls}, {@code metadata}, {@code
   * delegators}, {@code retiring} or {@code future} is {@code encodeNullStrictMaybe} of {@code
   * SNothing} ({@code f6}), not an empty container. An empty delegator list is {@code SJust} of an
   * empty set.
   */
  record StakePoolState(
      byte[] vrf,
      BlsKeyState bls,
      BigInteger pledge,
      BigInteger cost,
      Ratio margin,
      Credential account,
      List<byte[]> owners,
      List<byte[]> relays,
      PoolMetadata metadata,
      BigInteger deposit,
      BigInteger numDelegators,
      List<Credential> delegators,
      BigInteger retiring,
      FuturePoolParams future) {

    StakePoolState {
      vrf = vrf.clone();
      owners = copyAll(owners);
      relays = copyAll(relays);
      delegators = delegators == null ? null : List.copyOf(delegators);
    }
  }

  /** One map row. The pool id is the map key, not a field of the 14-element value. */
  record StakePoolRow(byte[] poolId, StakePoolState state) {

    StakePoolRow {
      poolId = poolId.clone();
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  static Committee decodeCommittee(byte[] cbor) {
    CborReader r = reader(cbor);
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("QueryResultLeiosCommittee is 2 fields, not " + n);
    }
    List<Seat> current = readSeats(r);
    Optional<List<Seat>> future = readListMaybe(r, W42StakingQueries::readSeats);
    requireDone(r);
    return new Committee(current, future);
  }

  static byte[] encodeCommittee(Committee committee) {
    return encodeCommittee(committee, LeiosPrototype.active());
  }

  /**
   * As {@link #encodeCommittee(Committee)} under an explicit generation — the serving ledger's
   * own ({@code LedgerState.leiosPrototype()}), not the process-wide armed one, so a per-instance
   * {@code V12_0} (or a flagless released-12.0.0 {@code NONE}) ledger encodes the #6381
   * three-field seat even when nothing is armed process-wide.
   */
  static byte[] encodeCommittee(Committee committee, LeiosPrototype prototype) {
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeSeats(w, committee.current(), prototype);
    writeListMaybe(w, committee.future(), (sw, seats) -> writeSeats(sw, seats, prototype));
    return w.toByteArray();
  }

  static List<StakePoolRow> decodeStakePoolState(byte[] cbor) {
    CborReader r = reader(cbor);
    List<StakePoolRow> rows = new ArrayList<>();
    forEachPair(
        r,
        r.readMapHeader(),
        () -> rows.add(new StakePoolRow(readBytes(r, 28), readStakePoolState(r))));
    requireDone(r);
    return List.copyOf(rows);
  }

  static byte[] encodeStakePoolState(List<StakePoolRow> rows) {
    List<StakePoolRow> sorted = new ArrayList<>(rows);
    sorted.sort((a, b) -> Arrays.compareUnsigned(a.poolId, b.poolId));
    CborWriter w = new CborWriter((int) Math.min(1 << 22, 16L + (long) sorted.size() * 256L));
    writeMapHeader(w, sorted.size());
    for (StakePoolRow row : sorted) {
      w.writeBytes(row.poolId);
      writeStakePoolState(w, row.state);
    }
    finishMap(w, sorted.size());
    return w.toByteArray();
  }

  private static List<Seat> readSeats(CborReader r) {
    List<Seat> seats = new ArrayList<>();
    forEach(r, r.readArrayHeader(), () -> seats.add(readSeat(r)));
    return seats;
  }

  private static Seat readSeat(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2 && n != 3) {
      throw new CborException("LeiosSeat is 2 or 3 fields, not " + n);
    }
    Ratio weight = readRatio(r);
    byte[] key = readListMaybe(r, W42StakingQueries::readVerificationKey).orElse(null);
    // cardano-ledger #6381: QueryResultLeiosSeat carries the seat's pool id as its third field
    // (real id from 12.0.0; upstream encoded a fake all-zero id before). Decode accepts both
    // arities; encode follows the armed generation (see writeSeats).
    byte[] poolId = n == 3 ? readBytes(r, 28) : null;
    return new Seat(weight, key, poolId);
  }

  private static byte[] readVerificationKey(CborReader r) {
    // W49 seats carry the 192-byte uncompressed key (#6290); below W49 the 96-byte compressed one.
    return LeiosPrototype.active().atLeast(LeiosPrototype.W49)
        ? readBytes(r, 192)
        : readBytes(r, 96);
  }

  private static void writeSeats(CborWriter w, List<Seat> seats, LeiosPrototype prototype) {
    // encCBOR of the seat list. The vendored committees have 0 or 2 seats, both definite arrays.
    // From V12_0 (cardano-ledger #6381) a seat is [weight, StrictMaybe key, poolId] — three
    // fields, the pool id the seat was selected for; below V12_0 the legacy two-field form. The
    // #6381 form also covers an unarmed NONE ledger (a flagless released-12.0.0 follower, per
    // LeiosPrototype#selectsLeiosCommitteeFromPoolDistr), judged on the caller's prototype.
    boolean v12 = prototype.selectsLeiosCommitteeFromPoolDistr();
    w.writeArrayHeader(seats.size());
    for (Seat seat : seats) {
      w.writeArrayHeader(v12 ? 3 : 2);
      writeRatio(w, seat.weight);
      if (seat.verificationKey == null) {
        w.writeArrayHeader(0);
      } else {
        w.writeArrayHeader(1).writeBytes(seat.verificationKey);
      }
      if (v12) {
        // The serving path (W42LedgerQueries) always carries the seat's pool id; a seat built
        // without one encodes upstream's pre-#6381 placeholder (28 zero bytes) rather than
        // failing the query.
        w.writeBytes(seat.poolId == null ? new byte[28] : seat.poolId);
      }
    }
  }

  private static StakePoolState readStakePoolState(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 14) {
      throw new CborException("QueryResultStakePoolState is 14 fields, not " + n);
    }
    byte[] vrf = readBytes(r, 32);
    BlsKeyState bls = readNullMaybe(r, W42StakingQueries::readBlsKeyState);
    BigInteger pledge = r.readBigInteger();
    BigInteger cost = r.readBigInteger();
    Ratio margin = readRatio(r);
    Credential account = readCredential(r);
    List<byte[]> owners = readHashSet(r);
    List<byte[]> relays = readRawItems(r);
    PoolMetadata metadata = readNullMaybe(r, W42StakingQueries::readMetadata);
    BigInteger deposit = r.readBigInteger();
    BigInteger numDelegators = r.readBigInteger();
    List<Credential> delegators = readNullMaybe(r, W42StakingQueries::readCredentialSet);
    BigInteger retiring = readNullMaybe(r, CborReader::readBigInteger);
    FuturePoolParams future = readNullMaybe(r, W42StakingQueries::readFutureParams);
    return new StakePoolState(
        vrf,
        bls,
        pledge,
        cost,
        margin,
        account,
        owners,
        relays,
        metadata,
        deposit,
        numDelegators,
        delegators,
        retiring,
        future);
  }

  private static void writeStakePoolState(CborWriter w, StakePoolState s) {
    w.writeArrayHeader(14).writeBytes(s.vrf);
    writeNullMaybe(w, s.bls, W42StakingQueries::writeBlsKeyState);
    w.writeInteger(s.pledge).writeInteger(s.cost);
    writeRatio(w, s.margin);
    writeCredential(w, s.account);
    writeHashSet(w, s.owners);
    writeRawItems(w, s.relays);
    writeNullMaybe(w, s.metadata, W42StakingQueries::writeMetadata);
    w.writeInteger(s.deposit).writeInteger(s.numDelegators);
    writeNullMaybe(w, s.delegators, W42StakingQueries::writeCredentialSet);
    writeNullMaybe(w, s.retiring, CborWriter::writeInteger);
    writeNullMaybe(w, s.future, W42StakingQueries::writeFutureParams);
  }

  private static BlsKeyState readBlsKeyState(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("BlsKeyState is 2 fields, not " + n);
    }
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
      // W49: [pk192, epoch] — the ledger state keeps the key but not the proof (#6226), so the
      // query answer carries no proof either.
      return new BlsKeyState(readBytes(r, 192), null, r.readBigInteger());
    }
    long keyLen = r.readArrayHeader();
    if (keyLen != 2) {
      throw new CborException("BlsKey is 2 fields, not " + keyLen);
    }
    return new BlsKeyState(readBytes(r, 96), readBytes(r, 48), r.readBigInteger());
  }

  private static void writeBlsKeyState(CborWriter w, BlsKeyState key) {
    if (key.possessionProof == null) {
      // W49: [pk192, epoch], no proof (#6226).
      w.writeArrayHeader(2).writeBytes(key.publicKey).writeInteger(key.epoch);
      return;
    }
    w.writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(key.publicKey)
        .writeBytes(key.possessionProof)
        .writeInteger(key.epoch);
  }

  private static PoolMetadata readMetadata(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("PoolMetadata is 2 fields, not " + n);
    }
    return new PoolMetadata(r.readTextString(), readBytes(r, -1));
  }

  private static void writeMetadata(CborWriter w, PoolMetadata metadata) {
    w.writeArrayHeader(2).writeText(metadata.url).writeBytes(metadata.hash);
  }

  private static FuturePoolParams readFutureParams(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 9 && n != 10) {
      throw new CborException("future StakePoolParams is 9 or 10 fields, not " + n);
    }
    byte[] poolId = readBytes(r, 28);
    byte[] vrf = readBytes(r, 32);
    byte[] leiosPk = null;
    byte[] leiosPop = null;
    if (n == 10) {
      long keyLen = r.readArrayHeader();
      if (keyLen != 2) {
        throw new CborException("future leios key is 2 fields, not " + keyLen);
      }
      // The future parameters echo the registration certificate, proof included: sizes are the
      // generation's ([bstr96, bstr48] below W49, [bstr192, bstr96] at W49).
      boolean w49 = LeiosPrototype.active().atLeast(LeiosPrototype.W49);
      leiosPk = readBytes(r, w49 ? 192 : 96);
      leiosPop = readBytes(r, w49 ? 96 : 48);
    }
    BigInteger pledge = r.readBigInteger();
    BigInteger cost = r.readBigInteger();
    Ratio margin = readRatio(r);
    byte[] rewardAccount = readBytes(r, 29);
    List<byte[]> owners = readHashSet(r);
    List<byte[]> relays = readRawItems(r);
    PoolMetadata metadata = isNull(r) ? readNull(r) : readMetadata(r);
    return new FuturePoolParams(
        poolId,
        vrf,
        leiosPk,
        leiosPop,
        pledge,
        cost,
        margin,
        rewardAccount,
        owners,
        relays,
        metadata);
  }

  private static PoolMetadata readNull(CborReader r) {
    r.readNull();
    return null;
  }

  private static void writeFutureParams(CborWriter w, FuturePoolParams p) {
    boolean leios = p.leiosPublicKey != null;
    w.writeArrayHeader(leios ? 10 : 9).writeBytes(p.poolId).writeBytes(p.vrf);
    if (leios) {
      w.writeArrayHeader(2).writeBytes(p.leiosPublicKey).writeBytes(p.leiosProof);
    }
    w.writeInteger(p.pledge).writeInteger(p.cost);
    writeRatio(w, p.margin);
    w.writeBytes(p.rewardAccount);
    writeHashSet(w, p.owners);
    writeRawItems(w, p.relays);
    if (p.metadata == null) {
      w.writeNull();
    } else {
      writeMetadata(w, p.metadata);
    }
  }

  private static Ratio readRatio(CborReader r) {
    long tag = r.readTag();
    if (tag != 30) {
      throw new CborException("unit interval tag " + tag + ", expected 30");
    }
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("unit interval is 2 fields, not " + n);
    }
    return new Ratio(r.readBigInteger(), r.readBigInteger());
  }

  private static void writeRatio(CborWriter w, Ratio ratio) {
    w.writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(ratio.numerator())
        .writeInteger(ratio.denominator());
  }

  private static Credential readCredential(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("credential is 2 fields, not " + n);
    }
    long kind = r.readUInt();
    if (kind != 0 && kind != 1) {
      throw new CborException("credential kind " + kind);
    }
    return new Credential(kind == 1, readBytes(r, 28));
  }

  private static void writeCredential(CborWriter w, Credential credential) {
    StakingQueryCodec.writeCredential(w, credential);
  }

  private static List<Credential> readCredentialSet(CborReader r) {
    requireSetTag(r);
    List<Credential> credentials = new ArrayList<>();
    forEach(r, r.readArrayHeader(), () -> credentials.add(readCredential(r)));
    return credentials;
  }

  private static void writeCredentialSet(CborWriter w, List<Credential> credentials) {
    List<Credential> sorted = new ArrayList<>(credentials);
    sorted.sort(StakingQueryCodec.CREDENTIAL_ORD);
    writeSetHeader(w, sorted.size());
    for (Credential credential : sorted) {
      writeCredential(w, credential);
    }
    finishSet(w, sorted.size());
  }

  private static List<byte[]> readHashSet(CborReader r) {
    requireSetTag(r);
    List<byte[]> hashes = new ArrayList<>();
    forEach(r, r.readArrayHeader(), () -> hashes.add(readBytes(r, 28)));
    return hashes;
  }

  private static void writeHashSet(CborWriter w, List<byte[]> hashes) {
    List<byte[]> sorted = new ArrayList<>(hashes);
    sorted.sort(UNSIGNED);
    writeSetHeader(w, sorted.size());
    for (byte[] hash : sorted) {
      w.writeBytes(hash);
    }
    finishSet(w, sorted.size());
  }

  /**
   * {@code encodeSet} at the Dijkstra version: tag 258, then a definite array up to 23 elements and
   * an indefinite one above (cardano-ledger {@code 9df9f98c} {@code Encoder.hs} {@code encodeSet}
   * over {@code variableListLenEncoding}; owners and delegators are {@code encCBOR} of a {@code
   * Set}, {@code Api/State/Query.hs:570-585}) (HC84). Close with {@link #finishSet}.
   */
  private static void writeSetHeader(CborWriter w, int size) {
    w.writeTag(SET_TAG);
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
    } else {
      w.beginIndefiniteArray();
    }
  }

  private static void finishSet(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
    }
  }

  /** A definite or indefinite array of raw CBOR items. Relays are a {@code StrictSeq}: definite. */
  private static List<byte[]> readRawItems(CborReader r) {
    List<byte[]> items = new ArrayList<>();
    forEach(r, r.readArrayHeader(), () -> items.add(CborSegments.bytes(r.readRawItem())));
    return items;
  }

  /**
   * The relay items as upstream's {@code encodeStrictSeq} writes them: definite up to 23 entries,
   * indefinite above (ZD188).
   */
  static void writeRawItems(CborWriter w, List<byte[]> items) {
    boolean indefinite = items.size() > 23;
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(items.size());
    }
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    if (indefinite) {
      w.writeBreak();
    }
  }

  private static void requireSetTag(CborReader r) {
    long tag = r.readTag();
    if (tag != SET_TAG) {
      throw new CborException("set tag " + tag + ", expected 258");
    }
  }

  private static byte[] readBytes(CborReader r, int expected) {
    byte[] bytes = CborSegments.bytes(r.readByteString());
    if (expected >= 0 && bytes.length != expected) {
      throw new CborException("byte string of " + bytes.length + ", expected " + expected);
    }
    return bytes;
  }

  private static boolean isNull(CborReader r) {
    return r.peekMajorType() == 7;
  }

  private interface ReadBody<T> {
    T read(CborReader reader);
  }

  private interface WriteBody<T> {
    void write(CborWriter writer, T value);
  }

  /** List-form {@code StrictMaybe}: {@code []} or {@code [x]}. */
  private static <T> Optional<T> readListMaybe(CborReader r, ReadBody<T> body) {
    long n = r.readArrayHeader();
    if (n == 0) {
      return Optional.empty();
    }
    if (n != 1) {
      throw new CborException("StrictMaybe list is 0 or 1, not " + n);
    }
    return Optional.of(body.read(r));
  }

  private static <T> void writeListMaybe(CborWriter w, Optional<T> value, WriteBody<T> body) {
    if (value.isEmpty()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1);
      body.write(w, value.get());
    }
  }

  /** {@code encodeNullStrictMaybe}: {@code f6}, or the value with no extra wrapper. */
  private static <T> T readNullMaybe(CborReader r, ReadBody<T> body) {
    if (!isNull(r)) {
      return body.read(r);
    }
    r.readNull();
    return null;
  }

  private static <T> void writeNullMaybe(CborWriter w, T value, WriteBody<T> body) {
    if (value == null) {
      w.writeNull();
    } else {
      body.write(w, value);
    }
  }

  private static void forEach(CborReader r, long n, Runnable body) {
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      body.run();
    }
  }

  private static void forEachPair(CborReader r, long n, Runnable body) {
    forEach(r, n, body);
  }

  private static void writeMapHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeMapHeader(size);
    } else {
      w.beginIndefiniteMap();
    }
  }

  private static void finishMap(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
    }
  }

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }

  private static void requireDone(CborReader r) {
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after the query result");
    }
  }

  private static List<byte[]> copyAll(List<byte[]> items) {
    List<byte[]> copy = new ArrayList<>(items.size());
    for (byte[] item : items) {
      copy.add(item.clone());
    }
    return List.copyOf(copy);
  }
}
