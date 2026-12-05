package io.github.emadalblueshi.vertx.s3.impl;

import java.lang.reflect.Proxy;

import io.github.emadalblueshi.vertx.s3.S3ObjectMetadata;
import io.github.emadalblueshi.vertx.s3.S3ObjectStream;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpClosedException;

/**
 * Test fixture: an object stream over a scripted response, which delivers an event only when the
 * test asks, on the stream's context. Tests use it to order an event against the stream's consumer
 * exactly, whatever the caller's threading model; over a real connection, which of the two comes
 * first depends on timing.
 */
public final class ScriptedObjectStream {

  private final ContextSupport.Caller owner;
  private final ObjectStreamImpl stream;
  private volatile Handler<Throwable> exceptionHandler;
  private volatile Context context;

  private ScriptedObjectStream(Vertx vertx) {
    this.owner = ContextSupport.capture(vertx);
    HttpClientRequest request = (HttpClientRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
      new Class<?>[] {HttpClientRequest.class}, (proxy, method, args) -> {
        if ("cancel".equals(method.getName())) {
          return owner.succeeded(true);
        }
        throw new UnsupportedOperationException(method.getName());
      });
    HttpClientResponse response = (HttpClientResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
      new Class<?>[] {HttpClientResponse.class}, (proxy, method, args) -> {
        switch (method.getName()) {
          case "request":
            return request;
          case "exceptionHandler":
            exceptionHandler = cast(args[0]);
            return proxy;
          case "handler":
          case "endHandler":
          case "pause":
          case "resume":
          case "fetch":
            return proxy;
          default:
            throw new UnsupportedOperationException(method.getName());
        }
      });
    this.stream = new ObjectStreamImpl(vertx, owner, response, new S3ObjectMetadata());
  }

  /**
   * Creates the stream as {@code getObjectStream} hands it out to the code that calls this:
   * paused, and delivering its events on that code's context (a verticle's own context).
   */
  public static ScriptedObjectStream create(Vertx vertx) {
    return new ScriptedObjectStream(vertx);
  }

  public S3ObjectStream stream() {
    return stream;
  }

  /** The context the stream delivers its events on, once {@link #cutOff()} has completed. */
  public Context context() {
    return context;
  }

  /**
   * Delivers, on the stream's context, what Vert.x reports when the connection closes: an
   * {@code HttpClosedException} to the response's exception handler, even while the stream is
   * paused. The Future completes there once it has been delivered.
   */
  public Future<Void> cutOff() {
    return owner.onContext(() -> {
      context = Vertx.currentContext();
      exceptionHandler.handle(new HttpClosedException("Connection was closed"));
      return owner.succeeded(null);
    });
  }

  /** Completes on the stream's context once every task queued there before this call has run. */
  public Future<Void> afterQueuedTasks() {
    Promise<Void> promise = owner.promise();
    owner.runOnContext(promise::complete);
    return promise.future();
  }

  @SuppressWarnings("unchecked")
  private static <T> T cast(Object value) {
    return (T) value;
  }
}
