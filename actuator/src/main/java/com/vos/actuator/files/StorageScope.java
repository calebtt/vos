package com.vos.actuator.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The set of explicit owner-granted directory roots (M3-FILE-01 #171): VOS touches storage only
 * inside these, never anywhere else.
 *
 * <p>Containment rules (every check fails closed):
 * <ul>
 *   <li>Each root is stored as its canonical {@link Path#toRealPath() real path} at grant time.</li>
 *   <li>Any candidate path carrying a {@code ..} element is refused outright
 *       ({@link #REFUSED_TRAVERSAL}), whether or not it would land inside a grant.</li>
 *   <li>The candidate's real path must lie strictly inside a granted root
 *       ({@link #REFUSED_OUTSIDE}); the root directory itself is not a file target.</li>
 *   <li>The candidate as given must already equal its real path: a path with any symlink component
 *       (even one pointing back inside a grant) is refused ({@link #REFUSED_SYMLINK}).</li>
 * </ul>
 */
public final class StorageScope {
    public static final String REFUSED_OUTSIDE = "outside_granted_storage";
    public static final String REFUSED_TRAVERSAL = "path_traversal";
    public static final String REFUSED_SYMLINK = "symlink_refused";
    public static final String REFUSED_NOT_FOUND = "not_found";
    public static final String REFUSED_NO_GRANT = "no_storage_grant";
    public static final String REFUSED_BAD_ID = "malformed_file_id";

    /** Outcome of a containment check: {@link #ok()} iff {@code refusal == null}. */
    public record Resolution(GrantedRoot root, Path realPath, String relativePath, String refusal) {
        public boolean ok() {
            return refusal == null;
        }

        static Resolution refused(String why) {
            return new Resolution(null, null, null, why);
        }
    }

    private final Map<String, GrantedRoot> roots = new LinkedHashMap<>();

    /**
     * Grants {@code dir} under {@code id}/{@code tag}. The directory must exist, be a directory, and
     * must not overlap an existing grant. Returns the stored root.
     */
    public synchronized GrantedRoot grant(String id, String tag, Path dir) throws IOException {
        if (id == null || !id.matches("[a-z0-9_]{1,32}")) {
            throw new IllegalArgumentException("grant id must match [a-z0-9_]{1,32}");
        }
        if (tag == null || tag.isBlank() || tag.length() > 64) {
            throw new IllegalArgumentException("grant tag required (<= 64 chars)");
        }
        Path real = dir.toRealPath();
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("granted root is not a directory");
        }
        for (GrantedRoot r : roots.values()) {
            if (!r.id().equals(id) && (real.startsWith(r.realPath()) || r.realPath().startsWith(real))) {
                throw new IllegalArgumentException("grant overlaps existing root " + r.id());
            }
        }
        GrantedRoot root = new GrantedRoot(id, tag.trim(), real);
        roots.put(id, root);
        return root;
    }

    public synchronized boolean revoke(String id) {
        return roots.remove(id) != null;
    }

    public synchronized List<GrantedRoot> roots() {
        return List.copyOf(roots.values());
    }

    public synchronized boolean hasAnyGrant() {
        return !roots.isEmpty();
    }

    public synchronized GrantedRoot root(String id) {
        return roots.get(id);
    }

    /** Verifies that {@code candidate} is an existing, symlink-free path strictly inside a grant. */
    public Resolution verify(Path candidate) {
        List<GrantedRoot> snapshot = roots();
        if (snapshot.isEmpty()) {
            return Resolution.refused(REFUSED_NO_GRANT);
        }
        if (candidate == null) {
            return Resolution.refused(REFUSED_OUTSIDE);
        }
        for (Path element : candidate) {
            if ("..".equals(element.toString())) {
                return Resolution.refused(REFUSED_TRAVERSAL);
            }
        }
        Path absolute = candidate.toAbsolutePath().normalize();
        if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            // Do not reveal existence of anything outside a grant: report "outside" first.
            return insideAnyLexically(snapshot, absolute)
                    ? Resolution.refused(REFUSED_NOT_FOUND)
                    : Resolution.refused(REFUSED_OUTSIDE);
        }
        Path real;
        try {
            real = absolute.toRealPath();
        } catch (IOException e) {
            return Resolution.refused(REFUSED_NOT_FOUND);
        }
        GrantedRoot owner = null;
        for (GrantedRoot r : snapshot) {
            if (real.startsWith(r.realPath()) && !real.equals(r.realPath())) {
                owner = r;
                break;
            }
        }
        if (owner == null) {
            return Resolution.refused(REFUSED_OUTSIDE);
        }
        if (!real.equals(absolute)) {
            return Resolution.refused(REFUSED_SYMLINK);
        }
        return new Resolution(owner, real, toRelative(owner.realPath(), real), null);
    }

    /** Resolves a grant-scoped id ({@code <rootId>:<relativePath>}) and verifies containment. */
    public Resolution resolveId(String fileId) {
        if (fileId == null) {
            return Resolution.refused(REFUSED_BAD_ID);
        }
        int colon = fileId.indexOf(':');
        if (colon <= 0 || colon == fileId.length() - 1) {
            return Resolution.refused(REFUSED_BAD_ID);
        }
        String rootId = fileId.substring(0, colon);
        String rel = fileId.substring(colon + 1);
        GrantedRoot root = root(rootId);
        if (root == null) {
            return Resolution.refused(hasAnyGrant() ? REFUSED_OUTSIDE : REFUSED_NO_GRANT);
        }
        if (rel.startsWith("/") || rel.startsWith("\\") || rel.indexOf('\0') >= 0) {
            return Resolution.refused(REFUSED_OUTSIDE);
        }
        for (String seg : rel.split("[/\\\\]")) {
            if ("..".equals(seg)) {
                return Resolution.refused(REFUSED_TRAVERSAL);
            }
        }
        Path candidate;
        try {
            candidate = root.realPath().resolve(rel);
        } catch (RuntimeException e) {
            return Resolution.refused(REFUSED_BAD_ID);
        }
        return verify(candidate);
    }

    /**
     * Builds a {@link FileEntry} for a verified regular file, or {@code null} if the resolution is
     * refused or the target is not a regular (non-symlink) file.
     */
    public static FileEntry entryFor(Resolution res) {
        if (res == null || !res.ok()) {
            return null;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(
                    res.realPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
                return null;
            }
            String name = res.realPath().getFileName().toString();
            return new FileEntry(
                    res.root().id(),
                    res.root().tag(),
                    res.relativePath(),
                    res.realPath(),
                    name,
                    attrs.size(),
                    attrs.lastModifiedTime().toMillis(),
                    MimeTypes.forName(name));
        } catch (IOException e) {
            return null;
        }
    }

    static String toRelative(Path root, Path real) {
        StringBuilder sb = new StringBuilder();
        for (Path p : root.relativize(real)) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(p.toString());
        }
        return sb.toString();
    }

    private static boolean insideAnyLexically(List<GrantedRoot> roots, Path absolute) {
        for (GrantedRoot r : roots) {
            if (absolute.startsWith(r.realPath()) && !absolute.equals(r.realPath())) {
                return true;
            }
        }
        return false;
    }
}
