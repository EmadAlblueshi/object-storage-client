package io.github.emadalblueshi.vertx.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.vertx.core.json.JsonObject;

/** The CopyObject data objects: defaults, copy semantics, JSON round trip. */
class S3CopyDataObjectsTest {

  @Test
  void copyOptionsDefaultToKeepingTheSourceMetadata() {
    S3CopyObjectOptions options = new S3CopyObjectOptions();
    assertEquals(S3MetadataDirective.COPY, options.getMetadataDirective());
    assertNull(options.getContentType());
    assertEquals(Map.of(), options.getUserMetadata());
    assertEquals(S3MetadataDirective.COPY, new S3CopyObjectOptions(new JsonObject()).getMetadataDirective());
    assertEquals(options.toJson(), new S3CopyObjectOptions(options.toJson()).toJson());
    assertThrows(NullPointerException.class, () -> options.setMetadataDirective(null));
  }

  @Test
  void copyOptionsCopyAndJson() {
    Map<String, String> source = new HashMap<>(Map.of("k", "v"));
    S3CopyObjectOptions options = new S3CopyObjectOptions().setMetadataDirective(S3MetadataDirective.REPLACE)
      .setContentType("video/mp4").setUserMetadata(source);
    source.put("later", "ignored");
    assertEquals(Map.of("k", "v"), options.getUserMetadata(), "the map is copied");
    JsonObject json = options.toJson();
    assertEquals(new JsonObject().put("metadataDirective", "REPLACE").put("contentType", "video/mp4")
      .put("userMetadata", new JsonObject().put("k", "v")), json);
    assertEquals(json, new S3CopyObjectOptions(json).toJson());
    S3CopyObjectOptions copy = new S3CopyObjectOptions(options);
    options.putUserMetadata("k", "changed").setMetadataDirective(S3MetadataDirective.COPY);
    assertEquals(json, copy.toJson(), "the copy is independent");
    assertThrows(UnsupportedOperationException.class, () -> options.getUserMetadata().put("x", "y"));
    assertEquals("S3CopyObjectOptions{metadataDirective=REPLACE, contentType=video/mp4, userMetadata={k=v}}",
      copy.toString());
  }

  @Test
  void anUnknownDirectiveInJsonIsRejected() {
    assertEquals(S3MetadataDirective.REPLACE,
      new S3CopyObjectOptions(new JsonObject().put("metadataDirective", "REPLACE")).getMetadataDirective());
    assertThrows(IllegalArgumentException.class,
      () -> new S3CopyObjectOptions(new JsonObject().put("metadataDirective", "MOVE")));
  }

  @Test
  void putUserMetadataAddsOrReplacesCaseInsensitively() {
    S3CopyObjectOptions options = new S3CopyObjectOptions()
      .putUserMetadata("Camera", "front")
      .putUserMetadata("owner-id", "42")
      .putUserMetadata("camera", "back");
    assertEquals(Map.of("owner-id", "42", "camera", "back"), options.getUserMetadata());
    assertEquals(List.of("owner-id", "camera"), new ArrayList<>(options.getUserMetadata().keySet()),
      "a replaced entry takes the new name and goes last");
    assertThrows(NullPointerException.class, () -> options.putUserMetadata(null, "v"));
    assertThrows(NullPointerException.class, () -> options.putUserMetadata("n", null));
    assertThrows(NullPointerException.class, () -> options.setUserMetadata(null));
    // putUserMetadata is not a JSON property of its own: only the map is written and read
    assertEquals(Set.of("metadataDirective", "userMetadata"), options.toJson().fieldNames());
  }

  @Test
  void copyResultCopyAndJson() {
    S3CopyObjectResult result = new S3CopyObjectResult().setEtag("\"e\"")
      .setLastModified(Instant.parse("2026-12-04T12:46:05.834Z"));
    JsonObject json = result.toJson();
    assertEquals(new JsonObject().put("etag", "\"e\"").put("lastModified", "2026-12-04T12:46:05.834Z"), json);
    assertEquals(json, new S3CopyObjectResult(json).toJson());
    assertEquals(json, new S3CopyObjectResult(result).toJson());
    assertEquals("S3CopyObjectResult{etag=\"e\", lastModified=2026-12-04T12:46:05.834Z}", result.toString());
    assertNull(new S3CopyObjectResult().getEtag());
  }
}
