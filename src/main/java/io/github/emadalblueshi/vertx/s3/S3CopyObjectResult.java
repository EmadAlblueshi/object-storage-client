package io.github.emadalblueshi.vertx.s3;

import java.time.Instant;

import io.vertx.codegen.annotations.DataObject;
import io.vertx.codegen.json.annotations.JsonGen;
import io.vertx.core.json.JsonObject;

/**
 * The result of {@link S3Client#copyObject(String, String, String, String)}: the copy's entity tag
 * and modification time, as the server reported them in its {@code CopyObjectResult}.
 */
@DataObject
@JsonGen(publicConverter = false)
public class S3CopyObjectResult {

  private String etag;
  private Instant lastModified;

  public S3CopyObjectResult() {
  }

  public S3CopyObjectResult(S3CopyObjectResult other) {
    this.etag = other.etag;
    this.lastModified = other.lastModified;
  }

  public S3CopyObjectResult(JsonObject json) {
    S3CopyObjectResultConverter.fromJson(json, this);
  }

  /** The copy's entity tag exactly as sent by the server, including its double quotes. */
  public String getEtag() {
    return etag;
  }

  public S3CopyObjectResult setEtag(String etag) {
    this.etag = etag;
    return this;
  }

  /**
   * When the copy was last modified, as the server reported it in the copy's result. It can be
   * more precise than {@link S3Client#headObject}'s, whose {@code Last-Modified} header has whole
   * seconds.
   */
  public Instant getLastModified() {
    return lastModified;
  }

  public S3CopyObjectResult setLastModified(Instant lastModified) {
    this.lastModified = lastModified;
    return this;
  }

  public JsonObject toJson() {
    JsonObject json = new JsonObject();
    S3CopyObjectResultConverter.toJson(this, json);
    return json;
  }

  @Override
  public String toString() {
    return "S3CopyObjectResult{etag=" + etag + ", lastModified=" + lastModified + '}';
  }
}
