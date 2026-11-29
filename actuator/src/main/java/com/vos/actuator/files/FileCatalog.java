package com.vos.actuator.files;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Metadata-only file search inside owner-granted roots (M3-FILE-01 #171).
 *
 * <p>Walks each {@link GrantedRoot} without following symlinks (symlinked files and directories are
 * skipped, never traversed), skips dot-files, bounds depth and visited-node count, re-verifies every
 * match through {@link StorageScope#verify}, and never opens file contents. Every search is audited
 * ({@code file.search}) with its goalId and result count, never with file names.
 */
public final class FileCatalog {
    public static final int MAX_DEPTH = 12;
    public static final int MAX_VISITED = 50_000;

    public record SearchResult(List<FileEntry> entries, boolean truncated, String refusal) {
        public boolean ok() {
            return refusal == null;
        }
    }

    private final StorageScope scope;
    private final Consumer<Map<String, Object>> audit;

    public FileCatalog(StorageScope scope, Consumer<Map<String, Object>> audit) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public StorageScope scope() {
        return scope;
    }

    public SearchResult search(String goalId, FileQuery query) {
        Objects.requireNonNull(query, "query");
        List<GrantedRoot> roots = scope.roots();
        if (roots.isEmpty()) {
            auditSearch(goalId, query, 0, 0, false, StorageScope.REFUSED_NO_GRANT);
            return new SearchResult(List.of(), false, StorageScope.REFUSED_NO_GRANT);
        }
        List<FileEntry> hits = new ArrayList<>();
        int[] visited = {0};
        boolean[] truncated = {false};
        int searchedRoots = 0;
        for (GrantedRoot root : roots) {
            boolean rootTagMatches = query.folderTag() == null
                    || root.tag().equalsIgnoreCase(query.folderTag())
                    || root.id().equalsIgnoreCase(query.folderTag());
            searchedRoots++;
            walk(root, query, rootTagMatches, hits, visited, truncated);
            if (truncated[0]) {
                break;
            }
        }
        hits.sort(Comparator.comparingLong(FileEntry::modifiedMs).reversed()
                .thenComparing(FileEntry::id));
        if (hits.size() > query.limit()) {
            hits = new ArrayList<>(hits.subList(0, query.limit()));
            truncated[0] = true;
        }
        auditSearch(goalId, query, searchedRoots, hits.size(), truncated[0], null);
        return new SearchResult(List.copyOf(hits), truncated[0], null);
    }

    private void walk(GrantedRoot root, FileQuery query, boolean rootTagMatches,
            List<FileEntry> hits, int[] visited, boolean[] truncated) {
        String tag = query.folderTag();
        try {
            Files.walkFileTree(root.realPath(), EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (++visited[0] > MAX_VISITED) {
                                truncated[0] = true;
                                return FileVisitResult.TERMINATE;
                            }
                            if (attrs.isSymbolicLink()) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            Path name = dir.getFileName();
                            if (!dir.equals(root.realPath()) && name != null && name.toString().startsWith(".")) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (++visited[0] > MAX_VISITED) {
                                truncated[0] = true;
                                return FileVisitResult.TERMINATE;
                            }
                            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                                return FileVisitResult.CONTINUE;
                            }
                            String name = file.getFileName().toString();
                            if (name.startsWith(".")) {
                                return FileVisitResult.CONTINUE;
                            }
                            if (!query.matchesFile(name, attrs.lastModifiedTime().toMillis())) {
                                return FileVisitResult.CONTINUE;
                            }
                            if (!rootTagMatches && !parentHasSegment(root.realPath(), file, tag)) {
                                return FileVisitResult.CONTINUE;
                            }
                            FileEntry entry = StorageScope.entryFor(scope.verify(file));
                            if (entry != null) {
                                hits.add(entry);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            // Unreadable root: report nothing from it rather than guessing.
        }
    }

    private static boolean parentHasSegment(Path root, Path file, String tag) {
        Path parent = root.relativize(file).getParent();
        if (parent == null || tag == null) {
            return false;
        }
        for (Path seg : parent) {
            if (seg.toString().equalsIgnoreCase(tag)) {
                return true;
            }
        }
        return false;
    }

    private void auditSearch(String goalId, FileQuery q, int roots, int results, boolean truncated, String refusal) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", refusal == null ? "file.search" : "file.search_refused");
        line.put("goalId", goalId == null ? "" : goalId);
        line.put("roots", roots);
        line.put("results", results);
        line.put("truncated", truncated);
        line.put("has_ext", !q.extensions().isEmpty());
        line.put("has_name", q.nameContains() != null || q.glob() != null);
        line.put("has_window", q.window() != null);
        line.put("has_folder", q.folderTag() != null);
        if (refusal != null) {
            line.put("reason", refusal);
        }
        audit.accept(line);
    }
}
