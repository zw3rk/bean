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
import java.io.*;
import java.util.*;

/**
 * Minimal HPROF referrer-analyzer (we own our tooling). Two-hop: target class -> its direct
 * referrers (hop1) -> their referrers (hop2), so we can name not just the Object[] that holds the
 * target but the collection/object that holds THAT array. Position-driven (byte counter = truth).
 * Args: <dump.hprof> <classNameSubstring>
 */
public final class HprofReferrers {
  static int idSize;
  static long pos;

  static final Map<Long, String> classNameByObjId = new HashMap<>();
  static final Map<Long, String> stringText = new HashMap<>();
  static final Map<Long, Long> superByClass = new HashMap<>();
  static final Map<Long, byte[]> fieldTypesByClass = new HashMap<>();
  static final Set<String> targetClassNames = new TreeSet<>();

  static long[] targetOids = new long[1 << 20]; static int targetCount = 0;
  static long[] hop1Oids = new long[1 << 16]; static int hop1Count = 0; static long[] hop1Sorted;
  static String TARGET;
  static final Map<String, long[]> histo1 = new HashMap<>(); // direct referrers of target
  static final Map<String, long[]> histo2 = new HashMap<>(); // referrers of hop1 (who holds the arrays)
  static boolean curRefsTarget, curRefsHop1; // per-object flags during a scan

  static final class Counting extends FilterInputStream {
    Counting(InputStream in) { super(in); }
    public int read() throws IOException { int b = in.read(); if (b >= 0) pos++; return b; }
    public int read(byte[] b, int o, int l) throws IOException { int n = in.read(b, o, l); if (n > 0) pos += n; return n; }
    public long skip(long n) throws IOException { long k = in.skip(n); if (k > 0) pos += k; return k; }
  }

  public static void main(String[] a) throws Exception {
    TARGET = a[1];
    try (DataInputStream in = open(a[0])) { readHeader(in); scan(in, 1); }
    long[] t = Arrays.copyOf(targetOids, targetCount); Arrays.sort(t); targetOids = t;
    System.out.println("target instances (" + TARGET + "): " + targetCount + "  classes: " + targetClassNames);
    try (DataInputStream in = open(a[0])) { readHeader(in); scan(in, 2); }
    hop1Sorted = Arrays.copyOf(hop1Oids, hop1Count); Arrays.sort(hop1Sorted);
    System.out.println("\n=== hop1: direct referrers of " + TARGET + " (" + hop1Count + " distinct holder objects) ===");
    dump(histo1);
    try (DataInputStream in = open(a[0])) { readHeader(in); scan(in, 3); }
    System.out.println("\n=== hop2: who holds those holders (the real owner) ===");
    dump(histo2);
  }

  static void dump(Map<String, long[]> h) {
    h.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
        .limit(20).forEach(e -> System.out.printf("  %12d  %s%n", e.getValue()[0], e.getKey()));
  }

  static DataInputStream open(String f) throws IOException { pos = 0; return new DataInputStream(new Counting(new BufferedInputStream(new FileInputStream(f), 1 << 20))); }
  static void readHeader(DataInputStream in) throws IOException { while (in.read() != 0) {} idSize = in.readInt(); in.readLong(); }
  static long readId(DataInputStream in) throws IOException { return idSize == 8 ? in.readLong() : (in.readInt() & 0xffffffffL); }
  static int typeSize(int t) { return switch (t) { case 2 -> idSize; case 4, 8 -> 1; case 5, 9 -> 2; case 6, 10 -> 4; case 7, 11 -> 8; default -> throw new IllegalStateException("bad type " + t); }; }
  static void skipFully(DataInputStream in, long n) throws IOException { long d = 0; while (d < n) { long k = in.skip(n - d); if (k <= 0) { if (in.read() < 0) return; k = 1; } d += k; } }

  static void scan(DataInputStream in, int pass) throws IOException {
    while (true) {
      int tag = in.read(); if (tag < 0) break;
      in.readInt(); long len = in.readInt() & 0xffffffffL;
      switch (tag) {
        case 0x01 -> { long id = readId(in); byte[] b = new byte[(int) (len - idSize)]; in.readFully(b); if (pass == 1) stringText.put(id, new String(b, "UTF-8")); }
        case 0x02 -> { in.readInt(); long cid = readId(in); in.readInt(); long nid = readId(in); if (pass == 1) classNameByObjId.put(cid, stringText.getOrDefault(nid, "?")); }
        case 0x0C, 0x1C -> heapDump(in, len, pass);
        default -> skipFully(in, len);
      }
    }
  }

  static void heapDump(DataInputStream in, long len, int pass) throws IOException {
    long segEnd = pos + len;
    while (pos < segEnd) {
      int sub = in.read();
      switch (sub) {
        case 0x20 -> classDump(in);
        case 0x21 -> instanceDump(in, pass);
        case 0x22 -> objArrayDump(in, pass);
        case 0x23 -> primArrayDump(in);
        case 0xFF, 0x05, 0x07 -> readId(in);
        case 0x01 -> { readId(in); readId(in); }
        case 0x02, 0x03, 0x08 -> { readId(in); in.readInt(); in.readInt(); }
        case 0x04, 0x06 -> { readId(in); in.readInt(); }
        default -> throw new IllegalStateException("drift @" + pos + " subtag 0x" + Integer.toHexString(sub));
      }
    }
  }

  static void classDump(DataInputStream in) throws IOException {
    long cid = readId(in); in.readInt(); long sup = readId(in);
    for (int i = 0; i < 5; i++) readId(in);
    in.readInt();
    int cpool = in.readUnsignedShort();
    for (int i = 0; i < cpool; i++) { in.readUnsignedShort(); int t = in.read(); skipFully(in, typeSize(t)); }
    int statics = in.readUnsignedShort();
    for (int i = 0; i < statics; i++) { readId(in); int t = in.read(); skipFully(in, typeSize(t)); }
    int ifields = in.readUnsignedShort();
    byte[] types = new byte[ifields];
    for (int i = 0; i < ifields; i++) { readId(in); types[i] = (byte) in.read(); }
    superByClass.put(cid, sup); fieldTypesByClass.put(cid, types);
  }

  static void instanceDump(DataInputStream in, int pass) throws IOException {
    long objId = readId(in); in.readInt(); long cid = readId(in); int nb = in.readInt();
    byte[] vals = new byte[nb]; in.readFully(vals);
    String cn = classNameByObjId.getOrDefault(cid, "?");
    if (pass == 1) { if (cn.contains(TARGET)) { addTarget(objId); targetClassNames.add(cn); } return; }
    boolean hitTarget = false, hitHop1 = false;
    int off = 0; long c = cid;
    while (c != 0) {
      byte[] ts = fieldTypesByClass.get(c); if (ts == null) break;
      for (byte tb : ts) { int t = tb & 0xff; if (t == 2) { long ref = readRef(vals, off); if (ref != 0) { if (pass == 2 && isTarget(ref)) hitTarget = true; if (pass == 3 && isHop1(ref)) hitHop1 = true; } } off += typeSize(t); }
      c = superByClass.getOrDefault(c, 0L);
    }
    if (pass == 2 && hitTarget) { addHop1(objId); bump(histo1, cn); }
    if (pass == 3 && hitHop1) bump(histo2, cn);
  }

  static void objArrayDump(DataInputStream in, int pass) throws IOException {
    long objId = readId(in); in.readInt(); int num = in.readInt(); long arr = readId(in);
    String cn = classNameByObjId.getOrDefault(arr, "[L?");
    boolean hitTarget = false, hitHop1 = false;
    for (int i = 0; i < num; i++) { long ref = readId(in); if (ref != 0) { if (pass == 2 && isTarget(ref)) hitTarget = true; if (pass == 3 && isHop1(ref)) hitHop1 = true; } }
    if (pass == 2 && hitTarget) { addHop1(objId); bump(histo1, cn); }
    if (pass == 3 && hitHop1) bump(histo2, cn);
  }

  static void primArrayDump(DataInputStream in) throws IOException { readId(in); in.readInt(); int num = in.readInt(); int t = in.read(); skipFully(in, (long) num * typeSize(t)); }

  static long readRef(byte[] b, int off) { long v = 0; for (int i = 0; i < idSize; i++) v = (v << 8) | (b[off + i] & 0xff); return v; }
  static void addTarget(long o) { if (targetCount == targetOids.length) targetOids = Arrays.copyOf(targetOids, targetOids.length * 2); targetOids[targetCount++] = o; }
  static void addHop1(long o) { if (hop1Count == hop1Oids.length) hop1Oids = Arrays.copyOf(hop1Oids, hop1Oids.length * 2); hop1Oids[hop1Count++] = o; }
  static boolean isTarget(long o) { return Arrays.binarySearch(targetOids, o) >= 0; }
  static boolean isHop1(long o) { return Arrays.binarySearch(hop1Sorted, o) >= 0; }
  static void bump(Map<String, long[]> h, String c) { h.computeIfAbsent(c, k -> new long[1])[0]++; }
}
