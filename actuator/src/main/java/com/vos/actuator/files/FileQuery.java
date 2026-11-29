package com.vos.actuator.files;

import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Immutable file search filters (M3-FILE-01 #171). All filters are ANDed; an unset filter matches
 * everything. Build with {@link #builder()}.
 */
public final class FileQuery {
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    private final Set<String> extensions;
    private final String nameContains;
    private final String glob;
    private final TimeWindow window;
    private final String folderTag;
    private final int limit;
    private final PathMatcher globMatcher;

    private FileQuery(Builder b) {
        this.extensions = Collections.unmodifiableSet(new LinkedHashSet<>(b.extensions));
        this.nameContains = b.nameContains;
        this.glob = b.glob;
        this.window = b.window;
        this.folderTag = b.folderTag;
        this.limit = Math.max(1, Math.min(MAX_LIMIT, b.limit));
        this.globMatcher = b.glob == null ? null : FileSystems.getDefault().getPathMatcher("glob:" + b.glob);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Set<String> extensions() {
        return extensions;
    }

    public String nameContains() {
        return nameContains;
    }

    public String glob() {
        return glob;
    }

    public TimeWindow window() {
        return window;
    }

    public String folderTag() {
        return folderTag;
    }

    public int limit() {
        return limit;
    }

    /** Matches name/extension/time filters (folder tag is applied by {@link FileCatalog}). */
    boolean matchesFile(String name, long modifiedMs) {
        if (!extensions.isEmpty() && !extensions.contains(MimeTypes.extension(name))) {
            return false;
        }
        if (nameContains != null && !name.toLowerCase(Locale.ROOT).contains(nameContains)) {
            return false;
        }
        if (globMatcher != null) {
            try {
                if (!globMatcher.matches(FileSystems.getDefault().getPath(name))) {
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
            }
        }
        return window == null || window.contains(modifiedMs);
    }

    public static final class Builder {
        private final Set<String> extensions = new LinkedHashSet<>();
        private String nameContains;
        private String glob;
        private TimeWindow window;
        private String folderTag;
        private int limit = DEFAULT_LIMIT;

        /** Adds an extension filter such as {@code "pdf"} or {@code ".PNG"}. */
        public Builder extension(String ext) {
            if (ext != null) {
                String e = ext.trim().toLowerCase(Locale.ROOT);
                if (e.startsWith(".")) {
                    e = e.substring(1);
                }
                if (!e.isEmpty() && e.matches("[a-z0-9]{1,10}")) {
                    extensions.add(e);
                } else {
                    throw new IllegalArgumentException("bad extension");
                }
            }
            return this;
        }

        public Builder nameContains(String s) {
            this.nameContains = s == null || s.isBlank() ? null : s.trim().toLowerCase(Locale.ROOT);
            return this;
        }

        /** File-name glob (e.g. {@code "IMG_*.jpg"}); path separators are not allowed. */
        public Builder glob(String g) {
            if (g == null || g.isBlank()) {
                this.glob = null;
                return this;
            }
            if (g.indexOf('/') >= 0 || g.indexOf('\\') >= 0 || g.contains("..") || g.length() > 128) {
                throw new IllegalArgumentException("glob must be a file-name pattern");
            }
            this.glob = g.trim();
            return this;
        }

        public Builder window(TimeWindow w) {
            this.window = w;
            return this;
        }

        /** Folder tag such as {@code "Downloads"} or {@code "Screenshots"} (grant tag or folder name). */
        public Builder folderTag(String tag) {
            this.folderTag = tag == null || tag.isBlank() ? null : tag.trim();
            return this;
        }

        public Builder limit(int n) {
            this.limit = n;
            return this;
        }

        public FileQuery build() {
            return new FileQuery(this);
        }
    }
}
