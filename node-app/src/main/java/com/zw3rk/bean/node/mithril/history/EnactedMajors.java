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
package com.zw3rk.bean.node.mithril.history;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.OptionalInt;
import java.util.TreeMap;

/**
 * NDC-A17: the protocol major ENACTED in the ledger at a slot, as the history scan's source of the
 * version a script is judged at.
 *
 * <p>A block header carries the version its producer can do, not the one the ledger enacted: a
 * producer stamps the NEXT major for the whole signalling window (bean's own note, {@code
 * ProtocolVersionEnactor}: "Preview signalling PV12 over enacted PV11"). Upstream judges {@code
 * validateScriptsWellFormed} at {@code pp ^. ppProtocolVersionL}, the enacted version. A
 * decode-only scan has no ledger, so the enacted major is an input: a table {@code firstSlot major}
 * (one line each, {@code #} comments), produced by whoever has the ledger (a replay, a node's
 * {@code GetCurrentPParams} at each epoch boundary, the chain's hard-fork enactments). The major in
 * force at a slot is the entry with the greatest {@code firstSlot} at or below it.
 *
 * <p>Without a table ({@link #unknown()}) the scan can only bound it, and the bound is a
 * convention, not a rule. Upstream bounds the header major only from above: {@code
 * HeaderProtVerTooHigh} (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Bbody.hs:303-321})
 * refuses a header major above {@code enacted + 1}, and only when the network is Mainnet or the
 * enacted major is already 12 or more (issue #5763), so preprod/preview Conway history below 12 and
 * all Babbage history have no upstream upper bound at all. Nothing upstream bounds the stamped
 * header from below: {@code ObsoleteNode} (Shelley {@code Chain.hs:72}; consensus {@code
 * EnvelopeChecks.hs:84}) compares the node's maximum SUPPORTED major, not the stamped one. That
 * {@code enacted <= h <= enacted + 1} holds is cardano-node's habit of hard-coding one protocol
 * version per era ({@code Protocol/Cardano.hs}); bean relies on it only to pick two candidates,
 * {@code h} and {@code h - 1}. {@link HistoryBlockDecode} judges both and calls a script malformed
 * only when BOTH refuse; a split verdict is reported as undetermined, never as clean and never as a
 * hit. Only a table is decisive, and per-network tables (not hard-coded epochs) are what the A10
 * gate needs.
 */
@FunctionalInterface
public interface EnactedMajors {

  /** The system property naming a table file for {@link #fromProperty()}. */
  String PROPERTY = "cardano.bean.scan.enactedMajors";

  /** The enacted major in force at {@code slot}, or empty when the source does not know it. */
  OptionalInt at(long slot);

  /** No source: every slot is unknown (see the class doc for what the scan does then). */
  static EnactedMajors unknown() {
    return slot -> OptionalInt.empty();
  }

  /**
   * The table {@code lines} ({@code firstSlot major}, whitespace separated, {@code #} comments).
   */
  static EnactedMajors parse(List<String> lines) {
    NavigableMap<Long, Integer> table = new TreeMap<>();
    int lineNo = 0;
    for (String raw : lines) {
      lineNo++;
      String line = raw.strip();
      int comment = line.indexOf('#');
      if (comment >= 0) {
        line = line.substring(0, comment).strip();
      }
      if (line.isEmpty()) {
        continue;
      }
      String[] parts = line.split("\\s+");
      if (parts.length != 2) {
        throw new IllegalArgumentException(
            "enacted-majors line "
                + lineNo
                + ": expected '<firstSlot> <major>', got '"
                + raw
                + "'");
      }
      long firstSlot;
      int major;
      try {
        firstSlot = Long.parseLong(parts[0]);
        major = Integer.parseInt(parts[1]);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "enacted-majors line " + lineNo + ": not numbers: '" + raw + "'", e);
      }
      if (firstSlot < 0 || major < 0) {
        throw new IllegalArgumentException("enacted-majors line " + lineNo + ": negative value");
      }
      Integer previous = table.put(firstSlot, major);
      if (previous != null) {
        throw new IllegalArgumentException(
            "enacted-majors line " + lineNo + ": slot " + firstSlot + " listed twice");
      }
    }
    int previous = Integer.MIN_VALUE;
    for (Map.Entry<Long, Integer> e : table.entrySet()) {
      if (e.getValue() < previous) {
        throw new IllegalArgumentException(
            "enacted-majors: the major falls from "
                + previous
                + " to "
                + e.getValue()
                + " at slot "
                + e.getKey()
                + " (a hard fork never un-enacts)");
      }
      previous = e.getValue();
    }
    NavigableMap<Long, Integer> frozen = java.util.Collections.unmodifiableNavigableMap(table);
    return slot -> {
      Map.Entry<Long, Integer> floor = frozen.floorEntry(slot);
      return floor == null ? OptionalInt.empty() : OptionalInt.of(floor.getValue());
    };
  }

  /** {@link #parse} of the file at {@code path}. */
  static EnactedMajors fromFile(Path path) {
    try {
      return parse(Files.readAllLines(path));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the enacted-majors table " + path, e);
    }
  }

  /**
   * The table named by the {@value #PROPERTY} property, or {@link #unknown()} when it is unset.
   * Reads the file on every call: callers that decode many blocks build it once.
   */
  static EnactedMajors fromProperty() {
    String path = System.getProperty(PROPERTY);
    return path == null || path.isBlank() ? unknown() : fromFile(Path.of(path.strip()));
  }
}
