package com.vos.actuator.files;

import java.nio.file.Path;
import java.util.Objects;

/**
 * One explicit owner-granted storage root (M3-FILE-01 #171). The {@link #realPath()} is the
 * canonical {@link Path#toRealPath real path} captured at grant time, so containment checks compare
 * real paths and a symlink planted later can never widen the grant.
 *
 * @param id       stable grant id (e.g. {@code "downloads"}); appears in {@link FileEntry#id()}
 * @param tag      owner-facing folder tag (e.g. {@code "Downloads"}, {@code "Screenshots"})
 * @param realPath canonical real path of the granted directory
 */
public record GrantedRoot(String id, String tag, Path realPath) {
    public GrantedRoot {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(tag, "tag");
        Objects.requireNonNull(realPath, "realPath");
        if (!realPath.isAbsolute()) {
            throw new IllegalArgumentException("granted root must be absolute");
        }
    }
}
