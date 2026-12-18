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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.PqHeaderValidator;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which operational certificates this chain has already seen introduced, keyed by {@code
 * (poolKeyHash, hotVkey, counter, kesPeriod)}. It serves two masters behind the {@code
 * opcertReuse} gate:
 *
 * <ul>
 *   <li>the forger: a certificate already introduced on this branch is emitted in the compact
 *       empty-auth form; a first use (or a use after {@link #rollbackPast(long)} unwound past its
 *       introduction) emits the full introduction form;
 *   <li>the validator ({@link PqHeaderValidator.IntroducedOpCertLookup}): an empty-auth header is
 *       accepted only when an ancestor introduced exactly this certificate.
 * </ul>
 *
 * <p>Introductions are recorded with the slot that introduced them so a rollback can unwind
 * precisely the certificates introduced after the rollback point.
 */
public final class PqOpCertTracker implements PqHeaderValidator.IntroducedOpCertLookup {

  private record CertKey(String poolHashHex, String hotVkeyHex, long counter, long kesPeriod) {}

  /** cert → introducing slot. */
  private final ConcurrentHashMap<CertKey, Long> introducedAtSlot = new ConcurrentHashMap<>();

  private static CertKey key(byte[] poolKeyHash, byte[] hotVkey, long counter, long kesPeriod) {
    return new CertKey(
        HexFormat.of().formatHex(poolKeyHash), HexFormat.of().formatHex(hotVkey), counter, kesPeriod);
  }

  /** Note that {@code slot} introduced this certificate on the current branch. */
  public void noteIntroduced(byte[] poolKeyHash, byte[] hotVkey, long counter, long kesPeriod, long slot) {
    introducedAtSlot.putIfAbsent(key(poolKeyHash, hotVkey, counter, kesPeriod), slot);
  }

  /** Note a decoded header's introduction, when it carries one. */
  public void noteHeader(PqHeaderCodec.Header header) {
    if (header.compact() && header.coldVkey() != null) {
      noteIntroduced(
          header.poolKeyHash(), header.hotVkey(), header.counter(), header.kesPeriod(), header.slot());
    }
  }

  /** Note a decoded IOG-profile header's introduction, when it carries one. */
  public void noteHeader(IogPqHeaderCodec.Header header) {
    if (header.introduced()) {
      noteIntroduced(
          header.poolKeyHash(), header.hotVkey(), header.counter(), header.kesPeriod(), header.slot());
    }
  }

  /**
   * Note the introduction carried by one raw stored header under {@code profile} (DINGO reads
   * {@link PqHeaderCodec}, IOG reads {@link IogPqHeaderCodec}). This is the DB-resume seed: a
   * tracker rebuilt after a restart knows nothing until the stored headers that introduced each
   * certificate are replayed through here, and without it the next reuse header is refused for
   * want of an ancestor. A header that does not decode under the profile (a pre-PQ block in a
   * resumed store, a foreign era's bytes) is skipped, never fatal.
   *
   * @return whether the header carried an introduction that is now recorded
   */
  public boolean noteHeaderBytes(byte[] rawHeader, PqProfile profile) {
    if (rawHeader == null || rawHeader.length == 0) {
      return false;
    }
    try {
      if (profile == PqProfile.IOG) {
        IogPqHeaderCodec.Header header =
            IogPqHeaderCodec.read(new CborReader(MemorySegment.ofArray(rawHeader)));
        boolean introduced = header.introduced();
        noteHeader(header);
        return introduced;
      }
      PqHeaderCodec.Header header =
          PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(rawHeader)));
      boolean introduced = header.compact() && header.coldVkey() != null;
      noteHeader(header);
      return introduced;
    } catch (RuntimeException undecodable) {
      return false;
    }
  }

  /**
   * Seed this tracker from raw stored headers (the DB-resume replay): every introduction among
   * them becomes known, so reuse headers validate immediately after a restart.
   *
   * @return how many headers carried an introduction
   */
  public int seedFromRawHeaders(Iterable<byte[]> rawHeaders, PqProfile profile) {
    int seeded = 0;
    for (byte[] raw : rawHeaders) {
      if (noteHeaderBytes(raw, profile)) {
        seeded++;
      }
    }
    return seeded;
  }

  /** {@link PqHeaderValidator.IntroducedOpCertLookup}: has an ancestor introduced exactly this cert? */
  @Override
  public boolean introduced(byte[] poolKeyHash, byte[] hotVkey, long counter, long kesPeriod) {
    return introducedAtSlot.containsKey(key(poolKeyHash, hotVkey, counter, kesPeriod));
  }

  /**
   * Roll the branch back to {@code slot}: forget every certificate introduced after it, so the
   * next forge/validation on the rewound branch re-introduces from scratch.
   */
  public void rollbackPast(long slot) {
    introducedAtSlot.entrySet().removeIf(e -> e.getValue() > slot);
  }

  /** Forget everything (epoch/key rotation, fresh boot from snapshot). */
  public void clear() {
    introducedAtSlot.clear();
  }

  /** How many certificates are currently recorded as introduced. */
  public int size() {
    return introducedAtSlot.size();
  }
}
