package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.vertx.core.buffer.Buffer;

/** A streamed upload's part: which chunks are kept as they are, which are merged, and how it streams. */
class PartChunksTest {

  private static Buffer chunk(int size, int fill) {
    byte[] bytes = new byte[size];
    java.util.Arrays.fill(bytes, (byte) fill);
    return Buffer.buffer(bytes);
  }

  private static List<Buffer> drain(PartChunks part) {
    List<Buffer> emitted = new ArrayList<>();
    part.handler(emitted::add);
    part.resume();
    return emitted;
  }

  @Test
  void chunksOfFourKibibytesOrMoreAreKeptAsTheyAre() {
    PartChunks part = new PartChunks();
    Buffer first = chunk(PartChunks.SMALL_CHUNK, 1);
    Buffer second = chunk(64 * 1024, 2);
    part.add(first);
    part.add(second);
    assertEquals(PartChunks.SMALL_CHUNK + 64 * 1024, part.length());
    List<Buffer> emitted = drain(part);
    assertEquals(2, emitted.size());
    assertSame(first, emitted.get(0));
    assertSame(second, emitted.get(1));
  }

  @Test
  void aSmallChunkBetweenLargeOnesIsKeptAsItIs() {
    PartChunks part = new PartChunks();
    Buffer small = chunk(100, 2);
    part.add(chunk(8 * 1024, 1));
    part.add(small);
    part.add(chunk(8 * 1024, 3));
    List<Buffer> emitted = drain(part);
    assertEquals(3, emitted.size());
    assertSame(small, emitted.get(1));
  }

  @Test
  void runsOfSmallChunksAreMergedInOrderIntoBuffersOfAtMost64Kibibytes() {
    PartChunks part = new PartChunks();
    Buffer expected = Buffer.buffer();
    for (int i = 0; i < 2000; i++) {
      Buffer small = chunk(100, i);
      expected.appendBuffer(small);
      part.add(small);
    }
    // 655 chunks of 100 bytes fill a 64 KiB buffer: three full buffers and one of 35 chunks
    assertEquals(4, part.heldBuffers());
    assertEquals(200_000, part.heldBytes());
    List<Buffer> emitted = drain(part);
    Buffer actual = Buffer.buffer();
    for (Buffer buffer : emitted) {
      assertTrue(buffer.length() <= PartChunks.MAX_COALESCED, "a merged buffer of " + buffer.length() + " bytes");
      actual.appendBuffer(buffer);
    }
    assertEquals(expected, actual);
    assertEquals(0, part.heldBuffers());
  }

  @Test
  void itEmitsOnlyOnDemandAndEndsOnce() {
    PartChunks part = new PartChunks();
    part.add(chunk(8 * 1024, 1));
    part.add(chunk(8 * 1024, 2));
    part.add(chunk(8 * 1024, 3));
    List<Buffer> emitted = new ArrayList<>();
    int[] ends = {0};
    part.handler(emitted::add);
    part.endHandler(v -> ends[0]++);
    assertEquals(0, emitted.size(), "handed out paused");

    part.fetch(1);
    assertEquals(1, emitted.size());
    assertEquals(2, part.heldBuffers(), "an emitted buffer is dropped");

    // A handler that pauses stops the emission at once
    part.handler(buffer -> {
      emitted.add(buffer);
      part.pause();
    });
    part.resume();
    assertEquals(2, emitted.size());
    assertEquals(0, ends[0]);

    part.handler(emitted::add);
    part.resume();
    assertEquals(3, emitted.size());
    assertEquals(1, ends[0]);
    part.resume();
    assertEquals(1, ends[0], "the end is delivered once");
  }

  @Test
  void anEmptyPartEndsWhenResumed() {
    PartChunks part = new PartChunks();
    part.add(Buffer.buffer());
    int[] ends = {0};
    part.endHandler(v -> ends[0]++);
    part.resume();
    assertEquals(0, part.length());
    assertEquals(1, ends[0]);
  }
}
