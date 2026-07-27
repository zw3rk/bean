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
package com.zw3rk.bean.index.rollback;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A small immutable chain window used by the preview rollback driver.
 *
 * <p>The first block is the rollback target, normally the LSM generation tip. Later blocks are real
 * settled blocks above that target and remain fetchable through BlockFetch while the scripted
 * ChainSync responder emits a rollback back to the target.
 */
public final class RollbackWindowChainReader implements ChainReader {

  private static final HexFormat HEX = HexFormat.of();

  private final List<Block> blocks;
  private final Map<Point, Integer> byPoint = new HashMap<>();
  private final Map<String, Integer> byHash = new HashMap<>();

  public RollbackWindowChainReader(List<Block> blocks) {
    if (blocks.isEmpty()) {
      throw new IllegalArgumentException("rollback window must contain at least the base block");
    }
    this.blocks = List.copyOf(blocks);
    long previousBlockNo = this.blocks.get(0).blockNo() - 1;
    for (int i = 0; i < this.blocks.size(); i++) {
      Block block = this.blocks.get(i);
      if (block.blockNo() != previousBlockNo + 1) {
        throw new IllegalArgumentException("rollback window blocks must be consecutive");
      }
      Point point = block.point();
      byPoint.put(point, i);
      byHash.put(HEX.formatHex(point.hash()), i);
      previousBlockNo = block.blockNo();
    }
  }

  public static RollbackWindowChainReader fromSettledBlocks(List<SettledBlockReader.Block> blocks) {
    List<Block> window = new ArrayList<>(blocks.size());
    for (SettledBlockReader.Block block : blocks) {
      window.add(
          new Block(
              block.blockNumber(),
              block.point().slot(),
              block.point().hash(),
              block.headerCbor(),
              block.bodyCbor()));
    }
    return new RollbackWindowChainReader(window);
  }

  public Point firstPoint() {
    return blocks.get(0).point();
  }

  public long firstBlockNo() {
    return blocks.get(0).blockNo();
  }

  public Point pointAtWindowIndex(int index) {
    return blocks.get(index).point();
  }

  public long blockNo(Point point) {
    Integer index = byPoint.get(point);
    if (index == null) {
      throw new IllegalArgumentException("point is not in rollback window: " + point);
    }
    return blocks.get(index).blockNo();
  }

  public int windowSize() {
    return blocks.size();
  }

  @Override
  public Tip tip() {
    Block tip = blocks.get(blocks.size() - 1);
    return new Tip(tip.point(), tip.blockNo());
  }

  public Tip tipAt(Point point) {
    return new Tip(point, blockNo(point));
  }

  @Override
  public Optional<Point> findIntersect(List<Point> candidates) {
    Point best = null;
    int bestIndex = -1;
    for (Point candidate : candidates) {
      if (candidate.isOrigin() && bestIndex < 0 && firstBlockNo() == 0) {
        best = Point.ORIGIN;
      }
      Integer index = byPoint.get(candidate);
      if (index != null && index > bestIndex) {
        bestIndex = index;
        best = candidate;
      }
    }
    return Optional.ofNullable(best);
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    int index;
    if (cursor.isOrigin()) {
      if (firstBlockNo() != 0) {
        return Optional.empty();
      }
      index = -1;
    } else {
      Integer found = byPoint.get(cursor);
      if (found == null) {
        return Optional.empty();
      }
      index = found;
    }
    int next = index + 1;
    if (next >= blocks.size()) {
      return Optional.empty();
    }
    Block block = blocks.get(next);
    return Optional.of(new ServedHeader(block.point(), block.header()));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    Integer index = byPoint.get(point);
    return index == null ? Optional.empty() : Optional.of(blocks.get(index).body());
  }

  public Optional<Block> blockByHash(byte[] hash) {
    Integer index = byHash.get(HEX.formatHex(hash));
    return index == null ? Optional.empty() : Optional.of(blocks.get(index));
  }

  /** Owner-local block value whose byte arrays are copied at construction and access. */
  public record Block(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    public Block {
      if (blockNo < 0) {
        throw new IllegalArgumentException("negative block number");
      }
      if (slotNo < 0) {
        throw new IllegalArgumentException("negative slot number");
      }
      hash = hash.clone();
      header = header.clone();
      body = body.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] header() {
      return header.clone();
    }

    @Override
    public byte[] body() {
      return body.clone();
    }

    public Point point() {
      return Point.at(slotNo, hash);
    }
  }
}
