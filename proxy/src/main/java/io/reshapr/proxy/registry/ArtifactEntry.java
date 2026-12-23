/*
 * Copyright The Reshapr Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.reshapr.proxy.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * An artifact as known by the gateway registry.
 * @param id The unique identifier of the artifact, which is the same for all versions of the same artifact.
 * @param  name The human-readable name of the artifact.
 * @param path The path of the artifact, which is the same for all versions of the same artifact.
 * @param type The type of the artifact.
 * @param mainArtifact Whether this artifact is the main artifact of its service.
 * @param content The content of the artifact.
 * @param relatedSecrets A map of related secrets.
 * @param contentDigest SHA-256 of the content, always computed from it. An artifact keeps its id when its content
 *                      is updated, so this is what tells two versions of the same artifact apart.
 */
public record ArtifactEntry(
      String id,
      String name,
      String path,
      ArtifactEntryType type,
      boolean mainArtifact,
      String content,
      Map<String, SecretEntry> relatedSecrets,
      String contentDigest) {

   public ArtifactEntry {
      relatedSecrets = relatedSecrets != null ? Map.copyOf(relatedSecrets) : Map.of();
      contentDigest = sha256(content);
   }

   public ArtifactEntry(String id, String name, String path, ArtifactEntryType type,
                        boolean mainArtifact, String content, Map<String, SecretEntry> relatedSecrets) {
      this(id, name, path, type, mainArtifact, content, relatedSecrets, null);
   }

   /** Backward-compatible constructor for artifacts that reference no secret. */
   public ArtifactEntry(String id, String name, String path, ArtifactEntryType type,
                        boolean mainArtifact, String content) {
      this(id, name, path, type, mainArtifact, content, Map.of());
   }

   private static String sha256(String content) {
      if (content == null) {
         return "";
      }
      try {
         return HexFormat.of().formatHex(
               MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
      } catch (NoSuchAlgorithmException e) {
         throw new IllegalStateException("SHA-256 is not available", e);
      }
   }
}
