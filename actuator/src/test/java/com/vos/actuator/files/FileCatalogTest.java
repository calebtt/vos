package com.vos.actuator.files;

import static com.vos.actuator.files.FileTestRig.DAY;
import static com.vos.actuator.files.FileTestRig.NOW;
import static com.vos.actuator.files.FileTestRig.ZONE;
import static com.vos.actuator.files.FileTestRig.file;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Before;
import org.junit.Test;

public class FileCatalogTest {
    private FileTestRig rig;

    @Before
    public void setUp() throws Exception {
        rig = new FileTestRig(true);
        file(rig.downloads, "invoice.pdf", NOW - DAY);                      // yesterday 15:00
        file(rig.downloads, "boarding-pass.PDF", NOW - DAY - 14 * 3_600_000L); // yesterday 01:00
        file(rig.downloads, "today.pdf", NOW - 3_600_000L);                 // today
        file(rig.downloads, "old.pdf", NOW - 10 * DAY);
        file(rig.downloads, "notes.txt", NOW - DAY);
        file(rig.downloads, ".hidden.pdf", NOW - DAY);
        file(rig.pictures, "Screenshots/Screenshot_1.png", NOW - 3 * DAY);
        file(rig.pictures, "Screenshots/Screenshot_2.png", NOW - 6 * DAY);
        file(rig.pictures, "Screenshots/Screenshot_old.png", NOW - 20 * DAY);
        file(rig.pictures, "Camera/IMG_1.jpg", NOW - 2 * DAY);
    }

    @Test
    public void findsYesterdaysPdfOnly() {
        FileQuery q = FileQuery.builder()
                .extension("pdf")
                .window(TimeWindow.parse("yesterday", NOW, ZONE))
                .build();
        FileCatalog.SearchResult r = rig.catalog.search("goal-pdf", q);
        assertTrue(r.ok());
        List<String> names = r.entries().stream().map(FileEntry::name).collect(Collectors.toList());
        assertEquals(List.of("invoice.pdf", "boarding-pass.PDF"), names); // newest first
        FileEntry e = r.entries().get(0);
        assertEquals("downloads:invoice.pdf", e.id());
        assertEquals("application/pdf", e.mimeType());
        assertEquals(NOW - DAY, e.modifiedMs());
        assertEquals("content of invoice.pdf".length(), e.sizeBytes());
        assertTrue(e.canonicalPath().startsWith(rig.downloads));
        assertFalse(e.toJson().toString().contains(rig.base.toString())); // no absolute path to the model

        Map<String, Object> line = rig.last("file.search");
        assertEquals("goal-pdf", line.get("goalId"));
        assertEquals(2, line.get("results"));
    }

    @Test
    public void findsLastWeeksScreenshotsByFolderTag() {
        FileQuery q = FileQuery.builder()
                .folderTag("Screenshots")
                .window(TimeWindow.parse("last week", NOW, ZONE))
                .build();
        FileCatalog.SearchResult r = rig.catalog.search("goal-shots", q);
        List<String> paths = r.entries().stream().map(FileEntry::relativePath).collect(Collectors.toList());
        assertEquals(List.of("Screenshots/Screenshot_1.png", "Screenshots/Screenshot_2.png"), paths);
        assertEquals("image/png", r.entries().get(0).mimeType());
        assertEquals("pictures", r.entries().get(0).rootId());
    }

    @Test
    public void grantTagGlobAndNameFilters() {
        assertEquals(5, rig.catalog.search("g", FileQuery.builder().folderTag("Downloads").build()).entries().size());
        assertEquals(List.of("Camera/IMG_1.jpg"), rig.catalog.search("g",
                FileQuery.builder().glob("IMG_*.jpg").build()).entries().stream()
                .map(FileEntry::relativePath).collect(Collectors.toList()));
        assertEquals(1, rig.catalog.search("g", FileQuery.builder().nameContains("BOARDING").build()).entries().size());
        FileCatalog.SearchResult limited = rig.catalog.search("g", FileQuery.builder().limit(2).build());
        assertEquals(2, limited.entries().size());
        assertTrue(limited.truncated());
    }

    @Test
    public void dotFilesAreSkipped() {
        FileCatalog.SearchResult r = rig.catalog.search("g", FileQuery.builder().nameContains("hidden").build());
        assertTrue(r.entries().isEmpty());
    }

    @Test
    public void symlinksNeverWidenTheSearch() throws Exception {
        file(rig.outside, "secret.pdf", NOW - DAY);
        file(rig.outside, "sub/deep.pdf", NOW - DAY);
        Files.createSymbolicLink(rig.downloads.resolve("link.pdf"), rig.outside.resolve("secret.pdf"));
        Files.createSymbolicLink(rig.downloads.resolve("escape"), rig.outside);
        FileCatalog.SearchResult r = rig.catalog.search("g", FileQuery.builder().extension("pdf").build());
        for (FileEntry e : r.entries()) {
            assertTrue(e.canonicalPath().startsWith(rig.downloads) || e.canonicalPath().startsWith(rig.pictures));
            assertFalse(e.name().equals("secret.pdf") || e.name().equals("deep.pdf") || e.name().equals("link.pdf"));
        }
        assertEquals(4, r.entries().size());
    }

    @Test
    public void noGrantMeansHonestRefusal() {
        StorageScope empty = new StorageScope();
        FileCatalog c = new FileCatalog(empty, rig.audits::add);
        FileCatalog.SearchResult r = c.search("g", FileQuery.builder().build());
        assertEquals(StorageScope.REFUSED_NO_GRANT, r.refusal());
        assertNotNull(rig.last("file.search_refused"));
    }

    @Test
    public void timeWindows() {
        TimeWindow y = TimeWindow.yesterday(NOW, ZONE);
        assertEquals(NOW - DAY - 15 * 3_600_000L, y.fromMs());
        assertEquals(NOW - 15 * 3_600_000L, y.toMs());
        TimeWindow w = TimeWindow.parse("Last  Week", NOW, ZONE);
        assertTrue(w.contains(NOW));
        assertTrue(w.contains(NOW - 7 * DAY));
        assertFalse(w.contains(NOW - 8 * DAY));
        assertNotNull(TimeWindow.parse("last 3 days", NOW, ZONE));
        assertNull(TimeWindow.parse("whenever", NOW, ZONE));
    }

    @Test(expected = IllegalArgumentException.class)
    public void globWithSeparatorRefused() {
        FileQuery.builder().glob("../*.pdf");
    }
}
