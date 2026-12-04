package io.github.emadalblueshi.vertx.s3.impl;

import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import io.github.emadalblueshi.vertx.s3.S3ClientException;
import io.github.emadalblueshi.vertx.s3.S3CompletedPart;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.streams.ReadStream;

/**
 * An upload from a {@link ReadStream} of unknown length: a single PutObject when the stream ends
 * within the first part, otherwise a multipart upload through the client's internal operations.
 * <ul>
 *   <li>The source is paused by the caller before the upload starts; its events are handled on the
 *   caller's context (inline when the source runs there, otherwise handed over in order), where all
 *   the state below lives.</li>
 *   <li>A part is kept as the source's chunks ({@link PartChunks}): nothing is copied but runs of
 *   tiny chunks, and the part is sent as a streamed body with its exact {@code Content-Length},
 *   each chunk dropped once written. A source must not change a buffer after emitting it.</li>
 *   <li>A full part is shipped only when the next byte (or the end) arrives, so the last part is
 *   never empty. One part uploads while the next one fills; when that one is full too, the source
 *   is paused until the upload finishes. At most two parts (plus the chunks that arrive after the
 *   pause) are held.</li>
 *   <li>Over plain HTTP each part is hashed incrementally as its chunks arrive; over HTTPS nothing
 *   is hashed ({@code UNSIGNED-PAYLOAD}).</li>
 *   <li>On any failure (source, part, completion, the part limit, or the client closing) the
 *   source is paused, an in-flight request is allowed to settle, the multipart upload is aborted,
 *   and the result fails with the original cause; a failed abort is attached as suppressed. When
 *   the client closes, a part in flight is reset instead, so the abort goes out while the
 *   transport is still open; a completion (or single PutObject) in flight is left to finish.</li>
 * </ul>
 */
final class StreamingUpload implements ActiveUpload {

  /** Hashing copies chunks through one array of this size, not a new array per chunk. */
  private static final int HASH_COPY_SIZE = 8 * 1024;

  private final S3ClientImpl client;
  private final ContextSupport.Caller caller;
  private final String bucket;
  private final String key;
  private final List<Map.Entry<String, String>> headers;
  private final ReadStream<Buffer> source;
  private final int partSize;
  private final int maxParts;
  private final boolean hashParts;
  private final Promise<String> result;

  // State, only touched on the caller's context
  private PartChunks current;
  private MessageDigest digest;
  private byte[] hashCopy;
  /** The part whose request is in flight, while its chunks are being written. */
  private PartChunks sending;
  /** The request of the part in flight; reset when the client closes. */
  private Transport.StreamedExchange partRequest;
  private final Deque<Buffer> backlog = new ArrayDeque<>();
  private final List<S3CompletedPart> parts = new ArrayList<>();
  private String uploadId;
  private int nextPartNumber = 1;
  /** A create, part upload, single PUT or completion is in flight. */
  private boolean busy;
  private boolean sourcePaused = true;
  private boolean ended;
  /** The cause once the upload has failed; it is then aborted when nothing is in flight. */
  private Throwable failure;
  /** The result is being (or has been) completed. */
  private boolean finishing;

  StreamingUpload(S3ClientImpl client, ContextSupport.Caller caller, String bucket, String key,
                  List<Map.Entry<String, String>> headers, ReadStream<Buffer> source, int partSize, int maxParts,
                  boolean hashParts) {
    this.client = client;
    this.caller = caller;
    this.bucket = bucket;
    this.key = key;
    this.headers = headers;
    this.source = source;
    this.partSize = partSize;
    this.maxParts = maxParts;
    this.hashParts = hashParts;
    this.result = caller.promise();
  }

  /** Starts reading the source, which the caller has already paused. */
  @Override
  public Future<String> start() {
    source.handler(chunk -> caller.execute(() -> onChunk(chunk)));
    source.exceptionHandler(cause -> caller.execute(() -> fail(cause)));
    source.endHandler(v -> caller.execute(this::onEnd));
    caller.execute(this::resumeSource);
    return result.future();
  }

  /**
   * Fails the upload because the client is closing, resetting the part in flight; the Future
   * completes once the upload is aborted (or finished anyway).
   */
  @Override
  public Future<Void> abortOnClose() {
    caller.execute(() -> {
      fail(new S3ClientException("The S3 client was closed during the upload", null));
      if (partRequest != null) {
        partRequest.reset(failure);
      }
    });
    return result.future().transform(ar -> caller.succeeded(null));
  }

  private void onChunk(Buffer chunk) {
    if (failure != null || finishing || ended) {
      return;
    }
    backlog.add(chunk);
    drain();
  }

  private void onEnd() {
    if (failure != null || finishing || ended) {
      return;
    }
    ended = true;
    finishIfIdle();
  }

  /** Moves the backlog into parts, shipping full parts while no other request is in flight. */
  private void drain() {
    while (!backlog.isEmpty() && failure == null) {
      if (current != null && current.length() == partSize) {
        // A full part, and more bytes follow: it isn't the last part
        if (busy) {
          pauseSource();
          return;
        }
        ship(false);
        if (failure != null) {
          return;
        }
        continue;
      }
      if (current == null) {
        current = new PartChunks();
        digest = hashParts ? HashUtil.sha256() : null;
      }
      Buffer chunk = backlog.poll();
      int room = (int) (partSize - current.length());
      if (chunk.length() > room) {
        backlog.addFirst(chunk.slice(room, chunk.length()));
        chunk = chunk.slice(0, room);
      }
      current.add(chunk);
      if (digest != null) {
        hash(chunk);
      }
    }
    if (failure == null && !ended) {
      resumeSource();
    }
  }

  /** Ships the current part: the multipart upload is created first if needed. */
  private void ship(boolean last) {
    if (nextPartNumber > maxParts) {
      fail(new S3ClientException("A streamed upload is limited to " + maxParts + " parts of " + partSize
        + " bytes (" + ((long) maxParts * partSize) + " bytes); upload a larger file with putFile", null));
      return;
    }
    int partNumber = nextPartNumber++;
    PartChunks body = current;
    String payloadHash = digest == null ? S3SignatureV4.UNSIGNED_PAYLOAD : HashUtil.hex(digest.digest());
    current = null;
    digest = null;
    busy = true;
    Future<String> id = uploadId != null ? caller.succeeded(uploadId)
      : client.createUpload(caller, bucket, key, headers).map(created -> uploadId = created);
    id.compose(created -> failure != null ? caller.<String>failed(failure) : sendPart(created, partNumber, body, payloadHash))
      .onComplete(ar -> {
        busy = false;
        sending = null;
        partRequest = null;
        if (ar.succeeded()) {
          parts.add(new S3CompletedPart(partNumber, ar.result()));
        } else if (failure == null) {
          failure = ar.cause();
        }
        if (failure != null) {
          abortAndFail();
        } else if (last) {
          complete();
        } else {
          drain();
          finishIfIdle();
        }
      });
  }

  /** Sends a part as a streamed body with its exact length; the Future gives its ETag. */
  private Future<String> sendPart(String uploadId, int partNumber, PartChunks body, String payloadHash) {
    sending = body;
    partRequest = client.uploadPartStreamed(caller, bucket, key, uploadId, partNumber, body, body.length(), payloadHash);
    return partRequest.response
      .compose(response -> {
        String etag = response.headers.get(HttpHeaders.ETAG);
        return etag == null || etag.isEmpty()
          ? caller.<String>failed(new S3ClientException("UploadPart response without an ETag (part " + partNumber + ")", null))
          : caller.succeeded(etag);
      });
  }

  /** Adds {@code chunk} to the part's digest, copying it through one reused array. */
  private void hash(Buffer chunk) {
    if (hashCopy == null) {
      hashCopy = new byte[HASH_COPY_SIZE];
    }
    int size = chunk.length();
    for (int start = 0; start < size; start += HASH_COPY_SIZE) {
      int end = Math.min(size, start + HASH_COPY_SIZE);
      chunk.getBytes(start, end, hashCopy, 0);
      digest.update(hashCopy, 0, end - start);
    }
  }

  /**
   * The buffers this upload holds: the part being filled, the chunks waiting for it, and what the
   * part in flight hasn't written yet. On the upload's context. For tests.
   */
  int heldBuffers() {
    return (current == null ? 0 : current.heldBuffers()) + backlog.size() + (sending == null ? 0 : sending.heldBuffers());
  }

  /** The bytes of {@link #heldBuffers()}. On the upload's context. For tests. */
  long heldBytes() {
    long held = (current == null ? 0 : current.heldBytes()) + (sending == null ? 0 : sending.heldBytes());
    for (Buffer chunk : backlog) {
      held += chunk.length();
    }
    return held;
  }

  /** Once the source has ended and nothing is pending: one PutObject, or the last part and completion. */
  private void finishIfIdle() {
    if (!ended || busy || !backlog.isEmpty() || failure != null || finishing) {
      return;
    }
    if (uploadId == null && nextPartNumber == 1) {
      finishing = true;
      busy = true;
      PartChunks body = current;
      String hash = digest == null ? null : HashUtil.hex(digest.digest());
      current = null;
      digest = null;
      Future<String> etag;
      if (body == null || body.length() == 0) {
        etag = client.putBuffered(caller, bucket, key, headers, Buffer.buffer(), hash);
      } else {
        sending = body;
        etag = client.putStreamed(caller, bucket, key, headers, body, body.length(),
            hash == null ? S3SignatureV4.UNSIGNED_PAYLOAD : hash).response
          .map(response -> response.headers.get(HttpHeaders.ETAG));
      }
      etag.onComplete(ar -> {
        busy = false;
        sending = null;
        client.unregister(this);
        if (ar.succeeded()) {
          result.tryComplete(ar.result());
        } else {
          result.tryFail(ar.cause());
        }
      });
    } else if (current != null) {
      ship(true);
    } else {
      complete();
    }
  }

  private void complete() {
    finishing = true;
    busy = true;
    client.completeUpload(caller, bucket, key, uploadId, parts).onComplete(ar -> {
      busy = false;
      if (ar.succeeded()) {
        client.unregister(this);
        result.tryComplete(ar.result());
      } else {
        finishing = false;
        failure = ar.cause();
        abortAndFail();
      }
    });
  }

  private void fail(Throwable cause) {
    if (failure != null || finishing && !busy) {
      return;
    }
    failure = cause;
    pauseSource();
    backlog.clear();
    current = null;
    digest = null;
    if (!busy) {
      abortAndFail();
    }
  }

  /** Aborts the multipart upload, if one was created, then fails the result with the original cause. */
  private void abortAndFail() {
    finishing = true;
    if (uploadId == null) {
      client.unregister(this);
      result.tryFail(failure);
      return;
    }
    client.abortUpload(caller, bucket, key, uploadId).onComplete(ar -> {
      if (ar.failed() && ar.cause() != failure) {
        failure.addSuppressed(ar.cause());
      }
      client.unregister(this);
      result.tryFail(failure);
    });
  }

  private void pauseSource() {
    if (!sourcePaused) {
      sourcePaused = true;
      try {
        source.pause();
      } catch (RuntimeException e) {
        // best effort: the upload is failing or waiting anyway
      }
    }
  }

  private void resumeSource() {
    if (sourcePaused) {
      sourcePaused = false;
      source.resume();
    }
  }
}
