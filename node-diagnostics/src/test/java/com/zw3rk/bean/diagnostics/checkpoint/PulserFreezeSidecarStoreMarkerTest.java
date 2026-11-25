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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-B11: the sidecar stores the {@code CommitteeMemberResigned} marker of a committee member, in
 * an additive, versioned format (5). Format 4 stored present hot keys only, so a TRUST resume lost
 * every marker and a resigned member's re-authorisation read as a first one (GOVCERT's {@code
 * ConwayCommitteeHasPreviouslyResigned}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/GovCert.hs:191-196}, tag {@code :194-199}). A format 4 file is still read: its
 * freeze and keys are good, but its markers are unknown, which the loader reports.
 */
final class PulserFreezeSidecarStoreMarkerTest {

  private static final Point POINT = new Point(42L, filled(32, 0x07));
  private static final byte[] PAYLOAD = {1, 2, 3};

  private static final Credential RESIGNED = Credential.keyHash(filled(28, 0xA1));
  private static final Credential ACTIVE_COLD = Credential.keyHash(filled(28, 0xA2));
  private static final Credential ACTIVE_HOT = Credential.keyHash(filled(28, 0xB2));
  private static final Credential SCRIPT_COLD = Credential.scriptHash(filled(28, 0xA3));

  private static Map<Credential, Optional<Credential>> keys() {
    Map<Credential, Optional<Credential>> keys = new LinkedHashMap<>();
    keys.put(RESIGNED, Optional.empty());
    keys.put(ACTIVE_COLD, Optional.of(ACTIVE_HOT));
    keys.put(SCRIPT_COLD, Optional.empty());
    return keys;
  }

  // ---- format 5 ---------------------------------------------------------------------------------

  /** (+) A resigned member round-trips as the marker, beside an authorised one. */
  @Test
  void aResignedMemberRoundTripsAsTheMarker(@TempDir Path tmp) throws IOException {
    PulserFreezeSidecarStore.write(tmp, POINT, PAYLOAD, keys());

    PulserFreezeSidecarStore.CommitteeKeys loaded =
        PulserFreezeSidecarStore.loadCommittee(tmp, POINT).orElseThrow();
    assertEquals(keys(), loaded.keys());
    assertEquals(Optional.empty(), loaded.keys().get(RESIGNED));
    assertTrue(loaded.keys().containsKey(RESIGNED), "an entry, not an absence");
    assertTrue(loaded.markersKnown());
    assertEquals(keys(), PulserFreezeSidecarStore.loadCommitteeHotKeys(tmp, POINT).orElseThrow());
    assertArrayEquals(PAYLOAD, PulserFreezeSidecarStore.load(tmp, POINT).orElseThrow());
  }

  /** (+) A node that resumed from a format 4 file writes keys whose markers are declared lost. */
  @Test
  void incompleteMarkersAreDeclaredAndRoundTrip(@TempDir Path tmp) throws IOException {
    PulserFreezeSidecarStore.write(tmp, POINT, PAYLOAD, keys(), false);
    PulserFreezeSidecarStore.CommitteeKeys loaded =
        PulserFreezeSidecarStore.loadCommittee(tmp, POINT).orElseThrow();
    assertFalse(loaded.markersKnown());
    assertEquals(keys(), loaded.keys());
  }

  /** (+) A sidecar written with no keys has no committee at all (TRUST stays refused upstream). */
  @Test
  void aSidecarWithoutKeysHasNoCommittee(@TempDir Path tmp) throws IOException {
    PulserFreezeSidecarStore.write(tmp, POINT, PAYLOAD);
    assertTrue(PulserFreezeSidecarStore.loadCommittee(tmp, POINT).isEmpty());
    assertTrue(PulserFreezeSidecarStore.loadCommitteeHotKeys(tmp, POINT).isEmpty());
    assertArrayEquals(PAYLOAD, PulserFreezeSidecarStore.load(tmp, POINT).orElseThrow());
  }

  // ---- format 4
  // -----------------------------------------------------------------------------------

  /**
   * (+) An old file still loads: the payload and the present keys are exact, and the markers are
   * reported unknown, which the node turns into an UNKNOWN committee (no committee rule judges).
   */
  @Test
  void aFormatFourFileLoadsWithUnknownMarkers(@TempDir Path tmp) throws Exception {
    writeFormatFour(tmp, Map.of(ACTIVE_COLD, ACTIVE_HOT));

    PulserFreezeSidecarStore.CommitteeKeys loaded =
        PulserFreezeSidecarStore.loadCommittee(tmp, POINT).orElseThrow();
    assertEquals(Map.of(ACTIVE_COLD, Optional.of(ACTIVE_HOT)), loaded.keys());
    assertFalse(loaded.markersKnown(), "format 4 never stored a marker");
    assertArrayEquals(PAYLOAD, PulserFreezeSidecarStore.load(tmp, POINT).orElseThrow());
  }

  /**
   * (+) A format 6 file loads: the TRUST-constitution bump keeps format 5's layout, so the
   * payload and the keys are exact and the markers are complete.
   */
  @Test
  void aFormatSixFileLoads(@TempDir Path tmp) throws Exception {
    writeRaw(tmp, 6, 7, Map.of(ACTIVE_COLD, ACTIVE_HOT), Boolean.TRUE);

    PulserFreezeSidecarStore.CommitteeKeys loaded =
        PulserFreezeSidecarStore.loadCommittee(tmp, POINT).orElseThrow();
    assertEquals(Map.of(ACTIVE_COLD, Optional.of(ACTIVE_HOT)), loaded.keys());
    assertTrue(loaded.markersKnown(), "format 6 stores the markers");
    assertArrayEquals(PAYLOAD, PulserFreezeSidecarStore.load(tmp, POINT).orElseThrow());
  }

  /**
   * (-) A file of any other version is refused: 3 (format 6 loads since TRUST-constitution), and 7
   * probes the future-version direction (a downgraded binary must refuse, never misparse).
   */
  @Test
  void otherVersionsAreRefused(@TempDir Path tmp) throws Exception {
    for (int version : new int[] {3, 7}) {
      writeRaw(tmp, version, 6, Map.of(ACTIVE_COLD, ACTIVE_HOT), null);
      assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty(), "version " + version);
    }
  }

  /** (-) The arity must match the version: format 4 with the marker flag, format 5 without it. */
  @Test
  void aLayoutThatDoesNotMatchItsVersionIsRefused(@TempDir Path tmp) throws Exception {
    writeRaw(tmp, 4, 7, Map.of(ACTIVE_COLD, ACTIVE_HOT), Boolean.TRUE);
    assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty());
    writeRaw(tmp, 5, 6, Map.of(ACTIVE_COLD, ACTIVE_HOT), null);
    assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty());
  }

  /** (-) A format 4 file cannot carry a null hot credential. */
  @Test
  void aFormatFourMarkerIsRefused(@TempDir Path tmp) throws Exception {
    CborWriter w = header(4, 6);
    w.writeArrayHeader(1).writeArrayHeader(2);
    writeCredential(w, RESIGNED);
    w.writeNull();
    seal(tmp, w);
    assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty());
  }

  /** Another point is no answer, for either format. */
  @Test
  void anotherPointIsEmpty(@TempDir Path tmp) throws IOException {
    PulserFreezeSidecarStore.write(tmp, POINT, PAYLOAD, keys());
    assertTrue(PulserFreezeSidecarStore.loadCommittee(tmp, new Point(43L, POINT.hash())).isEmpty());
  }

  // ---- raw writers: the format-4 layout is the one the previous binaries wrote -----------------

  private static void writeFormatFour(Path dir, Map<Credential, Credential> keys) throws Exception {
    writeRaw(dir, 4, 6, keys, null);
  }

  /** {@code [magic, version, slot, hash, payload, pairs...]} with {@code arity} (7 adds a flag). */
  private static void writeRaw(
      Path dir, int version, int arity, Map<Credential, Credential> keys, Boolean flag)
      throws Exception {
    CborWriter w = header(version, arity);
    w.writeArrayHeader(keys.size());
    for (Map.Entry<Credential, Credential> e : keys.entrySet()) {
      w.writeArrayHeader(2);
      writeCredential(w, e.getKey());
      writeCredential(w, e.getValue());
    }
    if (flag != null) {
      w.writeBool(flag);
    }
    seal(dir, w);
  }

  private static CborWriter header(int version, int arity) {
    return new CborWriter()
        .writeArrayHeader(arity)
        .writeText(PulserFreezeSidecarStore.MAGIC)
        .writeUInt(version)
        .writeInt(POINT.slotNo())
        .writeBytes(POINT.hash())
        .writeBytes(PAYLOAD);
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeBool(c.isScript()).writeBytes(c.hash());
  }

  private static void seal(Path dir, CborWriter w) throws Exception {
    byte[] body = w.toByteArray();
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
    byte[] out = Arrays.copyOf(body, body.length + digest.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    Files.write(PulserFreezeSidecarStore.defaultPath(dir), out);
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
