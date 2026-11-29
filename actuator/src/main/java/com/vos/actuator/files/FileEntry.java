package com.vos.actuator.files;

import java.nio.file.Path;
import java.util.Objects;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Structured metadata of one regular file found inside a {@link GrantedRoot} (M3-FILE-01 #171).
 * File contents are never read.
 *
 * @param rootId        id of the grant that contains the file
 * @param rootTag       owner-facing tag of that grant
 * @param relativePath  {@code /}-separated path relative to the grant root (no {@code ..})
 * @param canonicalPath real path on disk, always strictly inside the grant root
 * @param name          file name
 * @param sizeBytes     size in bytes
 * @param modifiedMs    last-modified time, epoch milliseconds
 * @param mimeType      MIME type derived from the extension
 */
public record FileEntry(
        String rootId,
        String rootTag,
        String relativePath,
        Path canonicalPath,
        String name,
        long sizeBytes,
        long modifiedMs,
        String mimeType) {
    public FileEntry {
        Objects.requireNonNull(rootId, "rootId");
        Objects.requireNonNull(relativePath, "relativePath");
        Objects.requireNonNull(canonicalPath, "canonicalPath");
        Objects.requireNonNull(name, "name");
    }

    /** Stable grant-scoped id: {@code <rootId>:<relativePath>}. Never an absolute path. */
    public String id() {
        return rootId + ":" + relativePath;
    }

    /** Model-safe JSON (no absolute path). */
    public JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("id", id())
                    .put("root", rootTag)
                    .put("path", relativePath)
                    .put("name", name)
                    .put("size_bytes", sizeBytes)
                    .put("modified_ms", modifiedMs)
                    .put("mime_type", mimeType);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
