package io.github.emadalblueshi.vertx.s3;

import io.vertx.codegen.annotations.VertxGen;

/**
 * What {@link S3Client#copyObject(String, String, String, String, S3CopyObjectOptions)} does with
 * the source object's metadata (S3's {@code x-amz-metadata-directive}).
 */
@VertxGen
public enum S3MetadataDirective {

  /**
   * The copy keeps the source's metadata: its content type, user metadata and the other headers
   * stored with it. The default.
   */
  COPY,

  /**
   * The copy gets the content type and user metadata given in the options, and none of the source's
   * metadata. Without a content type, the server sets its default (usually
   * {@code binary/octet-stream}).
   */
  REPLACE
}
