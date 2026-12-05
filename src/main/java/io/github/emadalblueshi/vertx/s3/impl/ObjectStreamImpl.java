package io.github.emadalblueshi.vertx.s3.impl;

import java.util.stream.Collector;

import io.github.emadalblueshi.vertx.s3.S3ClientException;
import io.github.emadalblueshi.vertx.s3.S3ObjectMetadata;
import io.github.emadalblueshi.vertx.s3.S3ObjectStream;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.streams.Pipe;
import io.vertx.core.streams.WriteStream;

/**
 * {@link S3ObjectStream} over a paused {@link HttpClientResponse}.
 * <p>
 * Its own handlers are attached to the response at construction: Vert.x drops body chunks that
 * arrive while no handler is set, and refuses handlers once the response has ended. Events are
 * forwarded to the user's handlers on the response's context, which is the context that called
 * {@code getObjectStream} (the transport issues the request there). Backpressure
 * ({@code pause}/{@code resume}/{@code fetch}) goes straight to the response.
 * <p>
 * {@code pipeTo}, {@code collect} and {@code pipe} are overridden: {@code ReadStream}'s defaults
 * build their Futures on context-less promises, so a pipe's would complete wherever its
 * destination completes {@code end()} (an {@code HttpServerResponse}'s on its connection's
 * context), and a listener attached to a complete one would run on the attaching thread. Their
 * Futures are bound to the context that calls them, as {@link #cancel()}'s is (Vert.x rule 3).
 * <p>
 * At most one terminal event is delivered: end, failure, or the cancellation failure. A failure
 * that finds no exception handler is kept and delivered, once, on the stream's context, to the
 * next one set: Vert.x reports a closed connection even while the stream is paused, possibly
 * before its consumer has attached, and a {@code collect}, {@code pipeTo} or {@code pipe} started
 * afterwards would otherwise wait forever.
 */
final class ObjectStreamImpl implements S3ObjectStream {

  private final Vertx vertx;
  private final ContextSupport.Caller owner;
  private final HttpClientResponse response;
  private final S3ObjectMetadata metadata;
  private Handler<Buffer> handler;
  private Handler<Void> endHandler;
  private Handler<Throwable> exceptionHandler;
  /** A terminal event happened (end, failure or cancellation). */
  private boolean done;
  private boolean cancelled;
  /** The terminal failure while no exception handler has received it, kept for the next one set. */
  private S3ClientException unreported;

  ObjectStreamImpl(Vertx vertx, ContextSupport.Caller owner, HttpClientResponse response, S3ObjectMetadata metadata) {
    this.vertx = vertx;
    this.owner = owner;
    this.response = response;
    this.metadata = metadata;
    response.handler(this::handleData);
    response.endHandler(this::handleEnd);
    response.exceptionHandler(this::handleFailure);
  }

  @Override
  public S3ObjectMetadata metadata() {
    return metadata;
  }

  @Override
  public Future<Void> cancel() {
    ContextSupport.Caller caller = ContextSupport.capture(vertx);
    synchronized (this) {
      if (done || cancelled) {
        return caller.succeeded(null);
      }
      cancelled = true;
    }
    // Delivered later on the stream's context, never from inside cancel()
    owner.runOnContext(() -> fail(cancelledException()));
    // Best-effort: closes the connection if the response is still in flight. If it has already
    // ended, the cancellation may fail or find nothing to cancel; that is ignored, because resuming
    // drains anything already received, so the connection is released in every case. Our handlers
    // ignore what follows.
    Future<Boolean> cancelling;
    try {
      cancelling = response.request().cancel();
    } catch (RuntimeException e) {
      cancelling = owner.succeeded(false);
    }
    response.resume();
    return caller.bind(cancelling.<Void>mapEmpty().otherwiseEmpty());
  }

  @Override
  public synchronized S3ObjectStream handler(Handler<Buffer> handler) {
    this.handler = handler;
    return this;
  }

  @Override
  public synchronized S3ObjectStream endHandler(Handler<Void> endHandler) {
    this.endHandler = endHandler;
    return this;
  }

  @Override
  public S3ObjectStream exceptionHandler(Handler<Throwable> handler) {
    boolean report;
    synchronized (this) {
      this.exceptionHandler = handler;
      report = handler != null && unreported != null;
    }
    if (report) {
      // Delivered later on the stream's context, never from inside this setter
      owner.runOnContext(this::report);
    }
    return this;
  }

  /** Like {@code pipeTo}, consumes the whole stream, so it also resumes it (it is handed out paused). */
  @Override
  public <R, A> Future<R> collect(Collector<Buffer, A, R> collector) {
    ContextSupport.Caller caller = ContextSupport.capture(vertx);
    Future<R> result = caller.bind(S3ObjectStream.super.collect(collector));
    resume();
    return result;
  }

  @Override
  public Future<Void> pipeTo(WriteStream<Buffer> dst) {
    ContextSupport.Caller caller = ContextSupport.capture(vertx);
    return caller.bind(S3ObjectStream.super.pipeTo(dst));
  }

  @Override
  public Pipe<Buffer> pipe() {
    return new BoundPipe(S3ObjectStream.super.pipe());
  }

  @Override
  public S3ObjectStream pause() {
    response.pause();
    return this;
  }

  @Override
  public S3ObjectStream resume() {
    response.resume();
    return this;
  }

  @Override
  public S3ObjectStream fetch(long amount) {
    response.fetch(amount);
    return this;
  }

  private void handleData(Buffer chunk) {
    Handler<Buffer> h;
    synchronized (this) {
      if (done || cancelled) {
        return;
      }
      h = handler;
    }
    if (h != null) {
      h.handle(chunk);
    }
  }

  private void handleEnd(Void v) {
    Handler<Void> h;
    synchronized (this) {
      if (done || cancelled) {
        return;
      }
      done = true;
      h = endHandler;
    }
    if (h != null) {
      h.handle(null);
    }
  }

  private void handleFailure(Throwable error) {
    boolean wasCancelled;
    synchronized (this) {
      wasCancelled = cancelled;
    }
    fail(wasCancelled ? cancelledException() : new S3ClientException("The object stream failed: " + error.getMessage(), error));
  }

  private void fail(S3ClientException error) {
    synchronized (this) {
      if (done) {
        return;
      }
      done = true;
      unreported = error;
    }
    report();
  }

  /** Delivers the terminal failure to the exception handler, once, or leaves it for the next one set. */
  private void report() {
    Handler<Throwable> h;
    S3ClientException error;
    synchronized (this) {
      h = exceptionHandler;
      error = unreported;
      if (h == null || error == null) {
        return;
      }
      unreported = null;
    }
    h.handle(error);
  }

  private static S3ClientException cancelledException() {
    return new S3ClientException("The object stream was cancelled", null);
  }

  /** {@code ReadStream}'s pipe, with the Future of {@code to} bound to the context that calls it. */
  private final class BoundPipe implements Pipe<Buffer> {

    private final Pipe<Buffer> pipe;

    BoundPipe(Pipe<Buffer> pipe) {
      this.pipe = pipe;
    }

    @Override
    public Pipe<Buffer> endOnFailure(boolean end) {
      pipe.endOnFailure(end);
      return this;
    }

    @Override
    public Pipe<Buffer> endOnSuccess(boolean end) {
      pipe.endOnSuccess(end);
      return this;
    }

    @Override
    public Pipe<Buffer> endOnComplete(boolean end) {
      pipe.endOnComplete(end);
      return this;
    }

    @Override
    public Future<Void> to(WriteStream<Buffer> dst) {
      ContextSupport.Caller caller = ContextSupport.capture(vertx);
      return caller.bind(pipe.to(dst));
    }

    @Override
    public void close() {
      pipe.close();
    }
  }
}
