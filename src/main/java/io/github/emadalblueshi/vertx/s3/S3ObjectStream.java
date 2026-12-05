package io.github.emadalblueshi.vertx.s3;

import io.vertx.codegen.annotations.CacheReturn;
import io.vertx.codegen.annotations.Fluent;
import io.vertx.codegen.annotations.VertxGen;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

/**
 * The body of an object being downloaded by {@link S3Client#getObjectStream}, with real
 * backpressure, plus its metadata.
 * <p>
 * The stream is handed out <strong>paused</strong>: no data flows until you set a handler and
 * call {@link #resume()} or {@link #fetch(long)}, or consume it with {@code pipeTo} (e.g. to an
 * {@code AsyncFile} or an {@code HttpServerResponse}) or {@code collect}, which resume it. Its
 * handlers run on the context that called {@code getObjectStream}. The Futures of
 * {@code pipeTo}, {@code collect} and a {@linkplain #pipe() pipe}'s {@code to} complete on the
 * context that calls them, as {@link #cancel()}'s does, even when the destination belongs to
 * another context. A failure while reading is reported to the
 * {@linkplain #exceptionHandler exception handler} as an {@link S3ClientException}. One that occurs
 * before an exception handler is set, such as a connection lost while the stream waits paused, is
 * reported, once, to the next one set: a {@code pipeTo}, {@code collect} or
 * {@linkplain #pipe() pipe} started afterwards fails with it instead of waiting.
 * <p>
 * <strong>Consume or cancel it.</strong> Until the stream ends, it holds a pooled HTTP
 * connection. A stream you don't read to the end must be {@linkplain #cancel() cancelled};
 * otherwise the connection is never released.
 */
@VertxGen
public interface S3ObjectStream extends ReadStream<Buffer> {

  /** The object's metadata, from the response headers. */
  @CacheReturn
  S3ObjectMetadata metadata();

  /**
   * Stops the download and releases its connection, closing it (not reused) if the response is
   * still arriving. Idempotent, and a no-op once the stream has ended. If the stream hadn't ended
   * or failed, its exception handler (the next one set, if none is set yet) then receives an
   * {@link S3ClientException} saying it was cancelled, so a pipe fails instead of hanging, even one
   * started after the cancellation; no data or end event follows.
   *
   * @return a future completed on the caller's context once the cancellation is done; it never
   *     fails (if the response had already ended, there is nothing left to close)
   */
  Future<Void> cancel();

  @Fluent
  @Override
  S3ObjectStream exceptionHandler(Handler<Throwable> handler);

  @Fluent
  @Override
  S3ObjectStream handler(Handler<Buffer> handler);

  @Fluent
  @Override
  S3ObjectStream pause();

  @Fluent
  @Override
  S3ObjectStream resume();

  @Fluent
  @Override
  S3ObjectStream fetch(long amount);

  @Fluent
  @Override
  S3ObjectStream endHandler(Handler<Void> endHandler);
}
