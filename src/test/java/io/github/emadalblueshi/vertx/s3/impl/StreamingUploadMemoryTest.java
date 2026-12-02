package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import io.github.emadalblueshi.vertx.s3.NettyLeakCheck;
import io.github.emadalblueshi.vertx.s3.S3Client;
import io.github.emadalblueshi.vertx.s3.S3ClientOptions;
import io.github.emadalblueshi.vertx.s3.S3Credentials;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.streams.ReadStream;

/**
 * What a streamed upload ({@code putObject} from a {@code ReadStream}) costs in memory, against a
 * local plain-HTTP stub that accepts the requests of a multipart upload and checks every body
 * against its signed SHA-256. The stub runs on its own {@code Vertx}.
 */
@ExtendWith(NettyLeakCheck.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StreamingUploadMemoryTest {

  private static final int MIB = 1024 * 1024;
  private static final String CREATED = "<InitiateMultipartUploadResult><UploadId>up-1</UploadId></InitiateMultipartUploadResult>";
  private static final String COMPLETED = "<CompleteMultipartUploadResult><ETag>\"etag-final\"</ETag></CompleteMultipartUploadResult>";

  private Vertx stubVertx;
  private HttpServer stub;
  private Vertx vertx;
  private S3ClientImpl client;
  /** Bytes of the PUT bodies the stub received. */
  private final AtomicLong received = new AtomicLong();
  /** When set, the stub completes {@link #partOneReceived} and withholds its reply to part 1 until this completes. */
  private volatile CompletableFuture<Void> partOneReply;
  private volatile CompletableFuture<Void> partOneReceived;

  @BeforeAll
  void start() throws Exception {
    stubVertx = Vertx.vertx();
    stub = stubVertx.createHttpServer().requestHandler(this::handle).listen(0, "localhost")
      .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    vertx = Vertx.vertx();
    client = (S3ClientImpl) S3Client.create(vertx, new S3ClientOptions()
      .setEndpoint("http://localhost:" + stub.actualPort())
      .setRegion("us-east-1")
      .setCredentials(new S3Credentials("access-key", "secret-key")));
  }

  @AfterAll
  void stop() throws Exception {
    client.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    vertx.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    stubVertx.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
  }

  /**
   * The parts are the source's own chunks, sent as they are: no part-sized buffer is grown or
   * copied. 24 MiB in 64 KiB chunks, three 8 MiB parts, each hashed (plain HTTP). With the source
   * on another {@code Vertx}, the uploading event loop's allocated bytes count only the client's
   * work. A part buffer grown by appending allocated 3 bytes per byte streamed (2 for its
   * regrowth, 1 for copies to hash the chunks); one copy per part would allocate over 1. Sending
   * the chunks leaves about 0.4: paranoid leak detection records stack traces at every buffer
   * access (about 0.01 without it).
   */
  @Test
  void theEventLoopAllocatesLessThanOneBytePerByteStreamed() throws Exception {
    int size = 24 * MIB;
    upload(size, 64 * 1024); // warm-up: the measured run uses compiled code
    long allocated = upload(size, 64 * 1024);
    double perByte = (double) allocated / size;
    System.out.printf("streamed upload of %d bytes in 64 KiB chunks: the event loop allocated %d bytes, %.2f per byte%n",
      size, allocated, perByte);
    assertTrue(perByte < 1, String.format("the event loop allocated %d bytes for %d streamed: %.2f per byte",
      allocated, size, perByte));
  }

  /**
   * A source emitting tiny chunks leaves a few buffers per part, not one per chunk. 100-byte chunks
   * and 256 KiB parts; the source runs on the upload's context, so the upload pauses it exactly
   * when it should. While the stub withholds its reply to part 1 (whose body it has received),
   * part 2 fills and the source is paused: the upload holds part 2, as a few 64 KiB buffers, and
   * what arrived after it (less than a chunk), nothing of part 1.
   */
  @Test
  void tinyChunksAreHeldInAFewBuffersPerPart() throws Exception {
    int partSize = 256 * 1024;
    int chunkSize = 100;
    int count = 6554; // two parts and a half
    received.set(0);
    CompletableFuture<Void> reply = new CompletableFuture<>();
    partOneReceived = new CompletableFuture<>();
    partOneReply = reply;
    CompletableFuture<String> done = new CompletableFuture<>();
    try {
      Context context = vertx.getOrCreateContext();
      CompletableFuture<StreamingUpload> started = new CompletableFuture<>();
      context.runOnContext(v -> {
        RepeatingSource source = new RepeatingSource(context, Buffer.buffer(new byte[chunkSize]), count);
        StreamingUpload upload = new StreamingUpload(client, ContextSupport.capture(vertx), "bucket", "tiny", List.of(),
          source, partSize, MultipartRequests.MAX_PARTS, true);
        upload.start().onComplete(ar -> {
          if (ar.succeeded()) {
            done.complete(ar.result());
          } else {
            done.completeExceptionally(ar.cause());
          }
        });
        started.complete(upload);
      });
      StreamingUpload upload = started.get(30, TimeUnit.SECONDS);
      partOneReceived.get(30, TimeUnit.SECONDS);
      CompletableFuture<long[]> held = new CompletableFuture<>();
      context.runOnContext(v -> held.complete(new long[] {upload.heldBuffers(), upload.heldBytes()}));
      long buffers = held.get(30, TimeUnit.SECONDS)[0];
      long bytes = held.get()[1];
      System.out.printf("100-byte chunks, 256 KiB parts: a waiting upload holds %d bytes in %d buffers%n", bytes, buffers);

      assertTrue(bytes > partSize && bytes <= partSize + chunkSize,
        "bytes held: " + bytes + ", expected part 2 (" + partSize + ") and less than a chunk after it");
      // Each 64 KiB buffer but the last holds more than 64 KiB less one chunk; one more for what follows
      long bound = (partSize + PartChunks.MAX_COALESCED - chunkSize - 1) / (PartChunks.MAX_COALESCED - chunkSize) + 1;
      assertTrue(buffers <= bound, "buffers held: " + buffers + ", at most " + bound + " (one per chunk would be "
        + (partSize / chunkSize + 1) + ")");

      reply.complete(null);
      assertEquals("\"etag-final\"", done.get(30, TimeUnit.SECONDS));
      assertEquals((long) count * chunkSize, received.get(), "body bytes the stub received");
    } finally {
      // Whatever happened, let the upload finish before the next test
      partOneReply = null;
      reply.complete(null);
      done.handle((etag, error) -> null).get(30, TimeUnit.SECONDS);
    }
  }

  /**
   * Uploads {@code size} bytes in chunks of {@code chunkSize} from a source on the stub's Vert.x,
   * starting on an event-loop context of the client's Vert.x, and returns the bytes that event loop
   * allocated until the upload completed there.
   */
  private long upload(int size, int chunkSize) throws Exception {
    received.set(0);
    Buffer chunk = Buffer.buffer(new byte[chunkSize]);
    RepeatingSource source = new RepeatingSource(stubVertx.getOrCreateContext(), chunk, size / chunkSize);
    Context context = vertx.getOrCreateContext();
    CompletableFuture<Long> allocated = new CompletableFuture<>();
    context.runOnContext(v -> {
      long thread = Thread.currentThread().getId();
      long before = allocatedBytes(thread);
      client.putObject("bucket", "key", source, null, S3ClientImpl.STREAM_PART_SIZE, MultipartRequests.MAX_PARTS)
        .onComplete(ar -> {
          long after = allocatedBytes(thread);
          if (ar.succeeded()) {
            allocated.complete(after - before);
          } else {
            allocated.completeExceptionally(ar.cause());
          }
        });
    });
    long result = allocated.get(120, TimeUnit.SECONDS);
    assertEquals(size, received.get(), "body bytes the stub received");
    return result;
  }

  private static long allocatedBytes(long thread) {
    return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getThreadAllocatedBytes(thread);
  }

  /** The requests of a multipart upload (or a single PutObject); a body must match its signed hash. */
  private void handle(HttpServerRequest request) {
    MessageDigest digest = HashUtil.sha256();
    long[] length = {0};
    request.handler(data -> {
      digest.update(data.getBytes());
      length[0] += data.length();
    });
    request.endHandler(v -> {
      if (request.method() == HttpMethod.PUT) {
        received.addAndGet(length[0]);
      }
      String signed = request.getHeader("x-amz-content-sha256");
      String actual = HashUtil.hex(digest.digest());
      String part = request.getParam("partNumber");
      CompletableFuture<Void> hold = partOneReply;
      if (signed != null && !signed.equals("UNSIGNED-PAYLOAD") && !signed.equals(actual)) {
        request.response().setStatusCode(400).end("<Error><Code>XAmzContentSHA256Mismatch</Code></Error>");
      } else if (request.method() == HttpMethod.POST && request.params().contains("uploads")) {
        request.response().end(CREATED);
      } else if (request.method() == HttpMethod.POST) {
        request.response().end(COMPLETED);
      } else if (request.method() == HttpMethod.PUT && "1".equals(part) && hold != null) {
        Context stubContext = Vertx.currentContext();
        partOneReceived.complete(null);
        hold.whenComplete((ok, error) -> stubContext.runOnContext(x ->
          request.response().putHeader("ETag", "\"etag-1\"").end()));
      } else if (request.method() == HttpMethod.PUT) {
        request.response().putHeader("ETag", "\"etag-" + (part == null ? "single" : part) + "\"").end();
      } else {
        request.response().setStatusCode(204).end();
      }
    });
  }

  /**
   * Emits the same chunk {@code count} times on its context, as fast as the reader lets it, then
   * ends. Like a real source on another context, it may emit one more chunk right after being
   * paused.
   */
  static final class RepeatingSource implements ReadStream<Buffer> {

    private final Context context;
    private final Buffer chunk;
    private int remaining;
    private volatile boolean paused = true;
    private volatile Handler<Buffer> handler;
    private volatile Handler<Void> endHandler;

    RepeatingSource(Context context, Buffer chunk, int count) {
      this.context = context;
      this.chunk = chunk;
      this.remaining = count;
    }

    @Override
    public ReadStream<Buffer> pause() {
      paused = true;
      return this;
    }

    @Override
    public ReadStream<Buffer> resume() {
      paused = false;
      context.runOnContext(v -> pump());
      return this;
    }

    @Override
    public ReadStream<Buffer> fetch(long amount) {
      return resume();
    }

    @Override
    public ReadStream<Buffer> handler(Handler<Buffer> handler) {
      this.handler = handler;
      return this;
    }

    @Override
    public ReadStream<Buffer> endHandler(Handler<Void> endHandler) {
      this.endHandler = endHandler;
      return this;
    }

    @Override
    public ReadStream<Buffer> exceptionHandler(Handler<Throwable> handler) {
      return this;
    }

    /** Runs on the source's context only. */
    private void pump() {
      while (!paused && remaining > 0) {
        remaining--;
        handler.handle(chunk);
      }
      if (remaining == 0 && !paused) {
        remaining = -1;
        endHandler.handle(null);
      }
    }
  }
}
