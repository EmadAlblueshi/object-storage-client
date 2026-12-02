package io.github.emadalblueshi.vertx.s3.impl;

import java.util.ArrayDeque;
import java.util.Deque;

import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

/**
 * One part of a streamed upload, kept as the chunks its source emitted, then read back as the
 * body of the part's request ({@link Transport#executeStreamed}).
 * <ul>
 *   <li>Chunks are kept as they are: nothing is copied and no part-sized buffer is allocated. Runs
 *   of two or more small chunks (under {@link #SMALL_CHUNK}) are appended into buffers of at most
 *   {@link #MAX_COALESCED} bytes instead, so a source emitting tiny chunks leaves a few buffers per
 *   part, not one per chunk; a small chunk between large ones stays as it is.</li>
 *   <li>As a stream, it emits its buffers in order, only while there is demand, then ends; each
 *   buffer is dropped as it is emitted, so the part's memory goes as its request is written.</li>
 *   <li>It keeps the source's buffers until they are written, as any {@code WriteStream} keeps the
 *   buffers it is given: a source must not change a buffer after emitting it. Vert.x buffers aren't
 *   reference counted, so a part that is dropped (failed or abandoned) leaves nothing to release.</li>
 *   <li>Used on the upload's context only.</li>
 * </ul>
 */
final class PartChunks implements ReadStream<Buffer> {

  /** Chunks shorter than this are appended into a shared buffer instead of being kept as they are. */
  static final int SMALL_CHUNK = 4 * 1024;
  /** The size of the buffers small chunks are appended into, at most; far from a humongous array. */
  static final int MAX_COALESCED = 64 * 1024;

  private final Deque<Buffer> buffers = new ArrayDeque<>();
  private long length;
  /** The buffer of the latest run of small chunks; appended to while it is the last buffer. */
  private Buffer coalescing;

  // As a stream
  private long demand;
  private boolean emitting;
  private boolean ended;
  private Handler<Buffer> handler;
  private Handler<Void> endHandler;

  /**
   * Appends {@code chunk} to the part. A small chunk joins a run of small chunks: appended to the
   * buffer of an ongoing run, or merged with the small chunk before it into a new buffer. Any other
   * chunk, and a small one between large ones, is kept as it is.
   */
  void add(Buffer chunk) {
    int size = chunk.length();
    if (size == 0) {
      return;
    }
    length += size;
    Buffer last = buffers.peekLast();
    if (size < SMALL_CHUNK && last != null && last.length() + size <= MAX_COALESCED) {
      if (last == coalescing) {
        coalescing.appendBuffer(chunk);
        return;
      }
      if (last.length() < SMALL_CHUNK) {
        // Sized for the two chunks, or in full once a run has filled a buffer (a flood of tiny chunks)
        boolean flood = coalescing != null && coalescing.length() > MAX_COALESCED - SMALL_CHUNK;
        buffers.pollLast();
        coalescing = Buffer.buffer(flood ? MAX_COALESCED : last.length() + size);
        coalescing.appendBuffer(last).appendBuffer(chunk);
        buffers.add(coalescing);
        return;
      }
    }
    buffers.add(chunk);
  }

  /** The part's length in bytes. */
  long length() {
    return length;
  }

  /** The buffers held: all of them until the part is sent, then those not emitted yet. For tests. */
  int heldBuffers() {
    return buffers.size();
  }

  /** The bytes of {@link #heldBuffers()}. For tests. */
  long heldBytes() {
    long held = 0;
    for (Buffer buffer : buffers) {
      held += buffer.length();
    }
    return held;
  }

  @Override
  public PartChunks handler(Handler<Buffer> handler) {
    this.handler = handler;
    return this;
  }

  @Override
  public PartChunks endHandler(Handler<Void> endHandler) {
    this.endHandler = endHandler;
    return this;
  }

  /** The buffers are in memory: the stream never fails. */
  @Override
  public PartChunks exceptionHandler(Handler<Throwable> handler) {
    return this;
  }

  @Override
  public PartChunks pause() {
    demand = 0;
    return this;
  }

  @Override
  public PartChunks resume() {
    return fetch(Long.MAX_VALUE);
  }

  @Override
  public PartChunks fetch(long amount) {
    if (amount > 0) {
      demand = Long.MAX_VALUE - demand <= amount ? Long.MAX_VALUE : demand + amount;
      emit();
    }
    return this;
  }

  /** Emits buffers while there is demand, then the end; a call from inside a handler only adds demand. */
  private void emit() {
    if (emitting) {
      return;
    }
    emitting = true;
    try {
      while (demand > 0 && !buffers.isEmpty()) {
        if (demand != Long.MAX_VALUE) {
          demand--;
        }
        Buffer next = buffers.poll();
        if (handler != null) {
          handler.handle(next);
        }
      }
      if (demand > 0 && !ended) {
        ended = true;
        coalescing = null;
        if (endHandler != null) {
          endHandler.handle(null);
        }
      }
    } finally {
      emitting = false;
    }
  }
}
