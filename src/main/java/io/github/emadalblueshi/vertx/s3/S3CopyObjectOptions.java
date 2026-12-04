package io.github.emadalblueshi.vertx.s3;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import io.vertx.codegen.annotations.DataObject;
import io.vertx.codegen.json.annotations.JsonGen;
import io.vertx.core.json.JsonObject;

/**
 * Optional settings for {@link S3Client#copyObject(String, String, String, String, S3CopyObjectOptions)}:
 * whether the copy keeps the source's metadata ({@link S3MetadataDirective#COPY}, the default) or
 * gets new metadata ({@link S3MetadataDirective#REPLACE}). A content type and user metadata are
 * only valid with {@code REPLACE}. Invalid values fail the operation with an
 * {@link S3ClientException} before any request is sent.
 */
@DataObject
@JsonGen(publicConverter = false)
public class S3CopyObjectOptions {

  private S3MetadataDirective metadataDirective = S3MetadataDirective.COPY;
  private String contentType;
  private Map<String, String> userMetadata = new LinkedHashMap<>();

  public S3CopyObjectOptions() {
  }

  public S3CopyObjectOptions(S3CopyObjectOptions other) {
    this.metadataDirective = other.metadataDirective;
    this.contentType = other.contentType;
    this.userMetadata = new LinkedHashMap<>(other.userMetadata);
  }

  public S3CopyObjectOptions(JsonObject json) {
    S3CopyObjectOptionsConverter.fromJson(json, this);
  }

  /**
   * What the copy does with the source's metadata: {@link S3MetadataDirective#COPY} (the default)
   * keeps it, {@link S3MetadataDirective#REPLACE} replaces it with this object's content type and
   * user metadata.
   */
  public S3MetadataDirective getMetadataDirective() {
    return metadataDirective;
  }

  /**
   * @throws NullPointerException if {@code metadataDirective} is {@code null}
   */
  public S3CopyObjectOptions setMetadataDirective(S3MetadataDirective metadataDirective) {
    this.metadataDirective = Objects.requireNonNull(metadataDirective, "metadataDirective");
    return this;
  }

  /**
   * With {@link S3MetadataDirective#REPLACE}, the copy's {@code Content-Type}; {@code null} lets
   * the server choose (usually {@code binary/octet-stream}). Not valid with
   * {@link S3MetadataDirective#COPY}.
   */
  public String getContentType() {
    return contentType;
  }

  public S3CopyObjectOptions setContentType(String contentType) {
    this.contentType = contentType;
    return this;
  }

  /**
   * With {@link S3MetadataDirective#REPLACE}, the copy's user metadata, under the same rules as
   * {@link S3PutObjectOptions#getUserMetadata()}. Not valid with {@link S3MetadataDirective#COPY}.
   * Unmodifiable.
   */
  public Map<String, String> getUserMetadata() {
    return Collections.unmodifiableMap(userMetadata);
  }

  /** Replaces all user metadata with a copy of {@code userMetadata}. */
  public S3CopyObjectOptions setUserMetadata(Map<String, String> userMetadata) {
    this.userMetadata = new LinkedHashMap<>(Objects.requireNonNull(userMetadata, "userMetadata"));
    return this;
  }

  /**
   * Adds one user metadata entry, replacing any entry whose name differs only in case. The rules of
   * {@link #getUserMetadata()} apply, checked by {@code copyObject}.
   *
   * @throws NullPointerException if {@code name} or {@code value} is {@code null}
   */
  public S3CopyObjectOptions putUserMetadata(String name, String value) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(value, "value");
    userMetadata.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
    userMetadata.put(name, value);
    return this;
  }

  public JsonObject toJson() {
    JsonObject json = new JsonObject();
    S3CopyObjectOptionsConverter.toJson(this, json);
    return json;
  }

  @Override
  public String toString() {
    return "S3CopyObjectOptions{metadataDirective=" + metadataDirective + ", contentType=" + contentType
      + ", userMetadata=" + userMetadata + '}';
  }
}
