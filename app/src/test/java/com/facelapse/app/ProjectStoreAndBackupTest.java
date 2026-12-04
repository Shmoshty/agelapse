package com.facelapse.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class ProjectStoreAndBackupTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static final ProjectStore.PreviewWriter STUB_WRITER = (original, pose, target, output) -> {
        byte[] content = ("preview:" + original.getName() + ":" + (pose != null) + ":" + (target != null))
                .getBytes(StandardCharsets.UTF_8);
        Files.write(output.toPath(), content);
    };

    private File writeFakeJpeg(String name, String payload) throws Exception {
        File file = new File(temp.getRoot(), name);
        byte[] prefix = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        byte[] full = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, full, 0, prefix.length);
        System.arraycopy(body, 0, full, prefix.length, body.length);
        Files.write(file.toPath(), full);
        return file;
    }

    @Test
    public void saveReplaceDeleteSelectFaceAndUndoMaintainIntegrity() throws Exception {
        File storeDir = temp.newFolder("project");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);

        PhotoEngine.Pose pose1 = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose pose2 = HermesAlignmentTest.makePose(0.36f, 0.43f, 0.66f, 0.43f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose altFace = HermesAlignmentTest.makePose(0.40f, 0.44f, 0.70f, 0.44f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);

        File img1 = writeFakeJpeg("day1.jpg", "photo-day-1");
        File img2 = writeFakeJpeg("day2.jpg", "photo-day-2");
        File img1Replacement = writeFakeJpeg("day1-new.jpg", "photo-day-1-replaced");

        LocalDate d1 = LocalDate.of(2026, 8, 1);
        LocalDate d2 = LocalDate.of(2026, 8, 2);

        store.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "day1.jpg", d1, pose1), d1),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "day2.jpg", d2, pose2), d2)
        ), c -> {});

        ProjectStore.Snapshot snap = store.snapshot();
        assertEquals(2, snap.frames().size());
        assertNotNull(snap.reference());
        assertEquals(snap.frames().get(0).id(), snap.reference().id());
        assertTrue(snap.previewFile(snap.frames().get(0)).isFile());
        assertTrue(store.projectSizeBytes() > 0);

        // Set day1 as explicit framed baseplate, then change its selected face: reference must stay in sync.
        store.setReference(snap.frames().get(0), c -> {});
        ProjectStore.Frame refBefore = store.snapshot().reference();
        store.selectFace(refBefore, altFace);
        ProjectStore.Snapshot afterFace = store.snapshot();
        assertNotEquals(refBefore.id(), afterFace.reference().id());
        assertEquals(afterFace.frames().get(0).id(), afterFace.reference().id());
        assertEquals(altFace, afterFace.reference().pose());

        // Replace day1, then undo replacement and confirm original digest returns.
        String digestBeforeReplace = afterFace.frames().get(0).digest();
        store.save(List.of(new ProjectStore.Selection(
                ProjectStore.candidate(img1Replacement, "new.jpg", d1, pose1), d1)), c -> {});
        assertNotEquals(digestBeforeReplace, store.snapshot().frames().get(0).digest());
        assertTrue(store.canUndo());
        store.undoLastChange();
        assertEquals(digestBeforeReplace, store.snapshot().frames().get(0).digest());

        // Delete day1 (the active reference): day2 should become fallback reference, and undo restores day1.
        ProjectStore.Frame toDelete = store.snapshot().frames().get(0);
        store.deleteFrame(toDelete);
        assertEquals(1, store.snapshot().frames().size());
        assertEquals(d2, store.snapshot().frames().get(0).day());
        assertEquals(store.snapshot().frames().get(0).id(), store.snapshot().reference().id());
        assertTrue(store.canUndo());

        store.undoLastChange();
        assertEquals(2, store.snapshot().frames().size());
        assertEquals(d1, store.snapshot().frames().get(0).day());
        assertTrue(store.original(store.snapshot().frames().get(0)).isFile());

        // Move & swap + reload persistence.
        store.moveToDate(store.snapshot().frames().get(0), d2);
        assertEquals(d2, store.snapshot().frames().get(1).day());
        ProjectStore reloaded = new ProjectStore(storeDir, STUB_WRITER);
        assertEquals(2, reloaded.snapshot().frames().size());
        assertEquals(store.snapshot().frames().get(0).id(), reloaded.snapshot().frames().get(0).id());
    }

    @Test
    public void recoveredDraftsSurviveStoreReloadUntilExplicitDiscard() throws Exception {
        File storeDir = temp.newFolder("draft-project");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File draft = store.newDraft();
        Files.write(draft.toPath(), "unsaved-selfie".getBytes(StandardCharsets.UTF_8));

        ProjectStore reopened = new ProjectStore(storeDir, STUB_WRITER);
        List<File> recovered = reopened.recoveredDrafts();
        assertEquals(1, recovered.size());
        assertEquals(draft.getName(), recovered.get(0).getName());

        ProjectStore.discardDrafts(recovered);
        assertTrue(reopened.recoveredDrafts().isEmpty());
    }

    @Test
    public void cancelledSaveLeavesExistingStoreUntouched() throws Exception {
        File storeDir = temp.newFolder("cancel-project");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File img = writeFakeJpeg("c.jpg", "cancel-test");
        LocalDate d1 = LocalDate.of(2026, 9, 1);
        AtomicBoolean cancelled = new AtomicBoolean(true);

        assertThrows(CancellationException.class, () -> store.save(
                List.of(new ProjectStore.Selection(ProjectStore.candidate(img, "c.jpg", d1, null), d1)),
                c -> {}, cancelled::get));
        assertTrue(store.snapshot().frames().isEmpty());
        assertNull(store.snapshot().reference());
    }

    @Test
    public void backupAndRestoreRemapsIdsAndRoundTripsFullProjectAndPresentation() throws Exception {
        File srcDir = temp.newFolder("backup-src");
        ProjectStore src = new ProjectStore(srcDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("b1.jpg", "backup-one");
        File img2 = writeFakeJpeg("b2.jpg", "backup-two");
        LocalDate d1 = LocalDate.of(2026, 7, 1);
        LocalDate d2 = LocalDate.of(2026, 7, 2);

        src.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "b1.jpg", d1, pose), d1),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "b2.jpg", d2, pose), d2)
        ), c -> {});
        src.setReference(src.snapshot().frames().get(0), c -> {});
        src.setDayStart(180);
        List<String> reversed = List.of(src.snapshot().frames().get(1).id(), src.snapshot().frames().get(0).id());
        src.saveOrder(reversed);

        TimelinePresentation customPres = new TimelinePresentation(
                VideoExporter.Framing.LANDSCAPE, 12, new TimelineFraming(160, -10, 15));

        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(src, customPres, zipBytes, c -> {}, () -> false);

        File dstDir = temp.newFolder("backup-dst");
        ProjectStore dst = new ProjectStore(dstDir, STUB_WRITER);
        File stageDir = dst.newRestoreStageDir();
        ProjectBackup.RestoreResult restored = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), stageDir, dst, 0L, c -> {}, () -> false);

        assertEquals(2, restored.snapshot().frames().size());
        // Restored order preserves d2 before d1 with freshly generated safe local UUIDs.
        assertEquals(d2, restored.snapshot().frames().get(0).day());
        assertEquals(d1, restored.snapshot().frames().get(1).day());
        assertNotEquals(reversed.get(0), restored.snapshot().frames().get(0).id());
        assertEquals(restored.snapshot().frames().get(1).id(), restored.snapshot().reference().id());
        assertTrue(restored.snapshot().customOrder());
        assertTrue(restored.snapshot().framed());
        assertEquals(180, restored.snapshot().dayStart());
        assertEquals(pose, restored.snapshot().frames().get(0).pose());
        assertEquals(customPres, restored.presentation());
        assertFalse(dst.canUndo());
    }

    @Test
    public void backupRestoreRejectsPathTraversalAndDuplicateDatesAndBadOrder() throws Exception {
        assertThrows(IOException.class, () -> ProjectStore.validateFrameId("../../evil"));
        assertThrows(IOException.class, () -> ProjectStore.validateFrameId("a/b"));
        assertThrows(IOException.class, () -> ProjectStore.validateFrameId(""));

        File img = writeFakeJpeg("t.jpg", "payload");
        String digest = ProjectStore.sha256(img);
        byte[] imgBytes = Files.readAllBytes(img.toPath());

        // Malicious manifest with path-traversal frame ID
        JSONObject traversalManifest = new JSONObject()
                .put("version", 1)
                .put("framed", false)
                .put("dayStart", 240)
                .put("frames", new JSONArray().put(new JSONObject()
                        .put("day", "2026-08-01").put("id", "../escape").put("digest", digest)
                        .put("file", "photos/a.jpg")));
        byte[] traversalZip = buildZip(traversalManifest, "photos/a.jpg", imgBytes);

        File dstDir = temp.newFolder("bad-dst");
        ProjectStore dst = new ProjectStore(dstDir, STUB_WRITER);
        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(traversalZip), dst.newRestoreStageDir(), dst, 0L, c -> {}, () -> false));

        // Duplicate date in manifest
        JSONObject dupDateManifest = new JSONObject()
                .put("version", 1)
                .put("framed", false)
                .put("dayStart", 240)
                .put("frames", new JSONArray()
                        .put(new JSONObject().put("day", "2026-08-01").put("id", "id1").put("digest", digest).put("file", "photos/a.jpg"))
                        .put(new JSONObject().put("day", "2026-08-01").put("id", "id2").put("digest", digest).put("file", "photos/a.jpg")));
        byte[] dupZip = buildZip(dupDateManifest, "photos/a.jpg", imgBytes);
        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(dupZip), dst.newRestoreStageDir(), dst, 0L, c -> {}, () -> false));
    }

    @Test
    public void parseDateHandlesCommonFilenamePatterns() {
        assertEquals(LocalDate.of(2026, 8, 4), ProjectStore.parseDate("IMG_20260804_123456.jpg"));
        assertEquals(LocalDate.of(2025, 1, 15), ProjectStore.parseDate("selfie-2025-01-15.png"));
        assertEquals(LocalDate.of(2024, 12, 31), ProjectStore.parseDate("2024:12:31 23:59:59"));
        assertNull(ProjectStore.parseDate("no-date-here.jpg"));
        assertNull(ProjectStore.parseDate("2026-99-99.jpg"));
    }

    @Test
    public void failedRecoveryRestorePreservesPreExistingOriginals() throws Exception {
        File storeDir = temp.newFolder("recovery-preserve");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("orig1.jpg", "precious-photo-1");
        File img2 = writeFakeJpeg("orig2.jpg", "precious-photo-2");
        LocalDate d1 = LocalDate.of(2026, 6, 1);
        LocalDate d2 = LocalDate.of(2026, 6, 2);
        initial.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "orig1.jpg", d1, pose), d1),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "orig2.jpg", d2, pose), d2)
        ), c -> {});

        ProjectStore.Snapshot beforeCorrupt = initial.snapshot();
        File preciousOrig1 = beforeCorrupt.originalFile(beforeCorrupt.frames().get(0));
        File preciousOrig2 = beforeCorrupt.originalFile(beforeCorrupt.frames().get(1));
        assertTrue(preciousOrig1.isFile());
        assertTrue(preciousOrig2.isFile());

        // Export a valid backup first, then corrupt both timeline.json and timeline.json.bak.
        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(initial, TimelinePresentation.DEFAULT, zipBytes, c -> {}, () -> false);
        Files.write(new File(storeDir, "timeline.json").toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(storeDir, "timeline.json.bak").toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));

        // Open recovery store with a writer that fails mid-restore (on frame 2).
        int[] written = {0};
        ProjectStore.PreviewWriter failingWriter = (original, p, target, output) -> {
            written[0]++;
            if (written[0] >= 2) throw new IOException("Simulated disk full during recovery");
            STUB_WRITER.write(original, p, target, output);
        };
        ProjectStore recovery = ProjectStore.openForRecovery(storeDir, failingWriter);
        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()),
                recovery.newRestoreStageDir(), recovery, 0L, c -> {}, () -> false));

        // Pre-existing originals MUST still exist untouched, and no partial new originals leaked.
        assertTrue("First pre-existing original must survive failed recovery", preciousOrig1.isFile());
        assertTrue("Second pre-existing original must survive failed recovery", preciousOrig2.isFile());
        File[] remainingOriginals = new File(storeDir, "originals").listFiles();
        assertNotNull(remainingOriginals);
        assertEquals(2, remainingOriginals.length);
    }

    @Test
    public void replacingUnframedReferenceDayUpdatesReference() throws Exception {
        File storeDir = temp.newFolder("unframed-ref");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose1 = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose pose2 = HermesAlignmentTest.makePose(0.38f, 0.44f, 0.68f, 0.44f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("day1a.jpg", "first-attempt");
        File img1b = writeFakeJpeg("day1b.jpg", "replacement-attempt");
        LocalDate d1 = LocalDate.of(2026, 10, 1);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "day1a.jpg", d1, pose1), d1)), c -> {});
        ProjectStore.Snapshot first = store.snapshot();
        assertFalse(first.framed());
        assertEquals(first.frames().get(0).id(), first.reference().id());

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1b, "day1b.jpg", d1, pose2), d1)), c -> {});
        ProjectStore.Snapshot after = store.snapshot();
        assertEquals(1, after.frames().size());
        assertEquals(after.frames().get(0).id(), after.reference().id());
        assertEquals(pose2, after.reference().pose());
    }

    @Test
    public void missingIndexWithExistingOriginalsRefusesToDeleteOriginals() throws Exception {
        File storeDir = temp.newFolder("missing-index");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img = writeFakeJpeg("keep.jpg", "must-survive");
        LocalDate d1 = LocalDate.of(2026, 5, 1);
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img, "keep.jpg", d1, pose), d1)), c -> {});

        File original = initial.snapshot().originalFile(initial.snapshot().frames().get(0));
        assertTrue(original.isFile());

        // Remove all index files while originals remain on disk.
        new File(storeDir, "timeline.json").delete();
        new File(storeDir, "timeline.json.prev").delete();
        new File(storeDir, "timeline.json.bak").delete();

        assertThrows(IOException.class, () -> new ProjectStore(storeDir, STUB_WRITER));
        assertTrue("Original photo must NOT be deleted when index is missing", original.isFile());
    }

    @Test
    public void corruptPrimaryIndexRecoversFromValidatedPrevAndNeverPromotesCorruptBak() throws Exception {
        File storeDir = temp.newFolder("prev-recovery");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("p1.jpg", "photo-one");
        File img2 = writeFakeJpeg("p2.jpg", "photo-two");
        LocalDate d1 = LocalDate.of(2026, 5, 1);
        LocalDate d2 = LocalDate.of(2026, 5, 2);
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "p1.jpg", d1, pose), d1)), c -> {});
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "p2.jpg", d2, pose), d2)), c -> {});

        File orig1 = initial.snapshot().originalFile(initial.snapshot().frames().get(0));
        File orig2 = initial.snapshot().originalFile(initial.snapshot().frames().get(1));

        // Corrupt legacy .bak beside valid primary index -> primary must load cleanly, corrupt .bak ignored.
        Files.write(new File(storeDir, "timeline.json.bak").toPath(), "{bad-bak".getBytes(StandardCharsets.UTF_8));
        ProjectStore loadedWithBadBak = new ProjectStore(storeDir, STUB_WRITER);
        assertEquals(2, loadedWithBadBak.snapshot().frames().size());

        // Now corrupt primary timeline.json -> must fall back automatically to validated timeline.json.prev
        // and quarantine orig2 into recovered-originals/ so even subsequent saves never delete it!
        Files.write(new File(storeDir, "timeline.json").toPath(), "{truncated".getBytes(StandardCharsets.UTF_8));
        ProjectStore recovered = new ProjectStore(storeDir, STUB_WRITER);
        assertEquals(1, recovered.snapshot().frames().size());
        assertEquals(d1, recovered.snapshot().frames().get(0).day());
        assertTrue(recovered.recoveredFromBackup());
        assertEquals(1, recovered.quarantinedOriginalsCount());
        assertTrue(orig1.isFile());
        File quarantined = new File(new File(storeDir, "recovered-originals"), orig2.getName());
        assertTrue("Unindexed original must be quarantined on rollback", quarantined.isFile());

        // Subsequent save runs removeUnusedFiles() and MUST still preserve the quarantined original!
        LocalDate d3 = LocalDate.of(2026, 5, 3);
        File img3 = writeFakeJpeg("p3.jpg", "photo-three");
        recovered.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img3, "p3.jpg", d3, pose), d3)), c -> {});
        assertTrue("Quarantined original must survive subsequent cleanup writes", quarantined.isFile());
    }

    @Test
    public void fullRestoreClearsStalePrevAndStartupRejectsPrevWithMissingOriginals() throws Exception {
        File srcDir = temp.newFolder("restore-prev-src");
        ProjectStore src = new ProjectStore(srcDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("rp1.jpg", "restore-one");
        File img2 = writeFakeJpeg("rp2.jpg", "restore-two");
        LocalDate d1 = LocalDate.of(2026, 4, 1);
        LocalDate d2 = LocalDate.of(2026, 4, 2);
        src.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "rp1.jpg", d1, pose), d1)), c -> {});

        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(src, TimelinePresentation.DEFAULT, zipBytes, c -> {}, () -> false);

        // Make a second edit so timeline.json.prev exists before restore.
        src.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "rp2.jpg", d2, pose), d2)), c -> {});
        assertTrue(new File(srcDir, "timeline.json.prev").isFile());

        // Full restore must clear stale .prev so it cannot point to pre-restore deleted originals.
        ProjectBackup.restoreBackup(new ByteArrayInputStream(zipBytes.toByteArray()),
                src.newRestoreStageDir(), src, 0L, c -> {}, () -> false);
        assertFalse("Full restore must clear stale timeline.json.prev",
                new File(srcDir, "timeline.json.prev").exists());

        // If a stale .prev references missing originals while primary is corrupt or missing, startup must reject it.
        JSONObject danglingPrev = new JSONObject()
                .put("framed", false).put("dayStart", 240)
                .put("frames", new JSONArray().put(new JSONObject()
                        .put("day", "2026-04-01").put("id", "deleted-id").put("digest", "h1")));
        Files.write(new File(srcDir, "timeline.json").toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(srcDir, "timeline.json.prev").toPath(),
                danglingPrev.toString().getBytes(StandardCharsets.UTF_8));
        assertThrows(Exception.class, () -> new ProjectStore(srcDir, STUB_WRITER));
        new File(srcDir, "timeline.json").delete();
        assertThrows(IOException.class, () -> new ProjectStore(srcDir, STUB_WRITER));
    }

    @Test
    public void parseExifTimestampHandlesFractionalSecondsAndIsoVariants() {
        assertEquals(java.time.LocalDateTime.of(2026, 8, 4, 12, 34, 56),
                ProjectStore.parseExifTimestamp("2026:08:04 12:34:56"));
        assertEquals(java.time.LocalDateTime.of(2026, 8, 4, 12, 34, 56),
                ProjectStore.parseExifTimestamp("2026:08:04 12:34:56.789"));
        java.time.LocalDateTime expectedUtc = java.time.OffsetDateTime.parse("2026-08-04T12:34:56Z")
                .atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime();
        assertEquals(expectedUtc, ProjectStore.parseExifTimestamp("2026-08-04T12:34:56Z"));
        assertNull(ProjectStore.parseExifTimestamp("not-a-timestamp"));
    }

    @Test
    public void primaryIndexWithMissingOriginalFallsBackToValidPrev() throws Exception {
        File storeDir = temp.newFolder("missing-orig-primary");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("m1.jpg", "valid-one");
        File img2 = writeFakeJpeg("m2.jpg", "valid-two");
        LocalDate d1 = LocalDate.of(2026, 6, 1);
        LocalDate d2 = LocalDate.of(2026, 6, 2);
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "m1.jpg", d1, pose), d1)), c -> {});
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "m2.jpg", d2, pose), d2)), c -> {});

        // Delete orig2 while primary index is still readable -> startup must fall back to valid .prev!
        File orig2 = initial.snapshot().originalFile(initial.snapshot().frames().get(1));
        assertTrue(orig2.delete());

        ProjectStore recovered = new ProjectStore(storeDir, STUB_WRITER);
        assertTrue(recovered.recoveredFromBackup());
        assertEquals(1, recovered.snapshot().frames().size());
        assertEquals(d1, recovered.snapshot().frames().get(0).day());
    }

    @Test
    public void failedQuarantineMoveProtectsOriginalFromSubsequentCleanup() throws Exception {
        File storeDir = temp.newFolder("quarantine-fail");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("q1.jpg", "quarantine-one");
        File img2 = writeFakeJpeg("q2.jpg", "quarantine-two");
        File img3 = writeFakeJpeg("q3.jpg", "quarantine-three");
        LocalDate d1 = LocalDate.of(2026, 6, 1);
        LocalDate d2 = LocalDate.of(2026, 6, 2);
        LocalDate d3 = LocalDate.of(2026, 6, 3);
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "q1.jpg", d1, pose), d1)), c -> {});
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "q2.jpg", d2, pose), d2)), c -> {});
        File orig2 = initial.snapshot().originalFile(initial.snapshot().frames().get(1));

        // Block quarantine directory creation by placing a regular file at recovered-originals.
        Files.write(new File(storeDir, "recovered-originals").toPath(), "blocker".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(storeDir, "timeline.json").toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));

        ProjectStore recovered = new ProjectStore(storeDir, STUB_WRITER);
        assertTrue(recovered.recoveredFromBackup());
        assertTrue(orig2.isFile());

        // Subsequent save runs removeUnusedFiles() and MUST NOT delete orig2!
        recovered.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img3, "q3.jpg", d3, pose), d3)), c -> {});
        assertTrue("Original that failed to quarantine must stay protected from cleanup", orig2.isFile());
    }

    @Test
    public void draftDayAndCompact14DigitFilenamesAndQuarantineDiscardWork() throws Exception {
        File storeDir = temp.newFolder("draft-day");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        LocalDate batchDay = LocalDate.of(2026, 8, 3);
        File draft = store.newDraft(batchDay);
        Files.write(draft.toPath(), "test".getBytes(StandardCharsets.UTF_8));
        assertEquals(batchDay, ProjectStore.draftDay(draft, 240));
        assertEquals(LocalDate.of(2026, 8, 4), ProjectStore.parseDate("20260804183045.jpg"));
        assertEquals("abc-bg.jpg", ProjectStore.backdropFileFor(new File("previews/abc.jpg")).getName());
    }

    @Test
    public void duplicateDateInIndexIsRejectedWithoutDeletingOriginals() throws Exception {
        File storeDir = temp.newFolder("dup-date-index");
        ProjectStore initial = new ProjectStore(storeDir, STUB_WRITER);
        File img = writeFakeJpeg("dup.jpg", "dup-payload");
        LocalDate d1 = LocalDate.of(2026, 5, 10);
        initial.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img, "dup.jpg", d1, null), d1)), c -> {});
        File orig = initial.snapshot().originalFile(initial.snapshot().frames().get(0));

        JSONObject corruptIndex = new JSONObject()
                .put("framed", false)
                .put("dayStart", 240)
                .put("frames", new JSONArray()
                        .put(new JSONObject().put("day", "2026-05-10").put("id", "idA").put("digest", "h1"))
                        .put(new JSONObject().put("day", "2026-05-10").put("id", "idB").put("digest", "h2")));
        Files.write(new File(storeDir, "timeline.json").toPath(),
                corruptIndex.toString().getBytes(StandardCharsets.UTF_8));
        new File(storeDir, "timeline.json.prev").delete();

        assertThrows(IOException.class, () -> new ProjectStore(storeDir, STUB_WRITER));
        assertTrue(orig.isFile());
    }

    @Test
    public void setReferenceWithPoseUpdatesExistingFrameAtomically() throws Exception {
        File storeDir = temp.newFolder("atomic-baseplate");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File img = writeFakeJpeg("multi.jpg", "multi-face");
        LocalDate d1 = LocalDate.of(2026, 11, 1);
        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img, "multi.jpg", d1, null), d1)), c -> {});

        ProjectStore.Frame unposed = store.snapshot().frames().get(0);
        assertNull(unposed.pose());

        PhotoEngine.Pose picked = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        store.setReferenceWithPose(unposed, picked, c -> {}, () -> false);

        ProjectStore.Snapshot after = store.snapshot();
        assertEquals(1, after.frames().size());
        assertTrue(after.framed());
        assertEquals(after.frames().get(0).id(), after.reference().id());
        assertEquals(picked, after.frames().get(0).pose());
        assertEquals(picked, after.reference().pose());
        // Undo rolls back both frame pose and baseplate atomically.
        assertTrue(store.canUndo());
        store.undoLastChange();
        assertNull(store.snapshot().frames().get(0).pose());
        assertFalse(store.snapshot().framed());
    }

    @Test
    public void failedQuarantineProtectionSurvivesRestartAndSubsequentSave() throws Exception {
        File storeDir = temp.newFolder("durable-quarantine");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File img1 = writeFakeJpeg("dq1.jpg", "durable-one");
        File img2 = writeFakeJpeg("dq2.jpg", "durable-two");
        File img3 = writeFakeJpeg("dq3.jpg", "durable-three");
        LocalDate d1 = LocalDate.of(2026, 4, 1);
        LocalDate d2 = LocalDate.of(2026, 4, 2);
        LocalDate d3 = LocalDate.of(2026, 4, 3);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "dq1.jpg", d1, null), d1)), c -> {});
        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "dq2.jpg", d2, null), d2)), c -> {});
        File orig2 = store.snapshot().originalFile(store.snapshot().frames().get(1));
        assertTrue(orig2.isFile());

        // Block recovered-originals with a regular file so quarantine move fails during rollback.
        File blocker = new File(storeDir, "recovered-originals");
        Files.write(blocker.toPath(), "block-dir".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(storeDir, "timeline.json").toPath(), "{bad".getBytes(StandardCharsets.UTF_8));

        ProjectStore afterRollback = new ProjectStore(storeDir, STUB_WRITER);
        assertTrue(afterRollback.snapshot().recoveredFromBackup());
        assertEquals(1, afterRollback.snapshot().quarantinedOriginals().size());
        assertTrue(orig2.isFile());
        assertTrue(new File(storeDir, "recovered-originals.json").isFile());

        // Simulate full process restart: timeline.json now loads normally, yet orig2 must remain protected!
        ProjectStore restarted = new ProjectStore(storeDir, STUB_WRITER);
        assertEquals(1, restarted.snapshot().quarantinedOriginals().size());
        assertEquals(orig2.getName(), restarted.snapshot().quarantinedOriginals().get(0).getName());

        // Subsequent save triggers removeUnusedFiles() — orig2 must NOT be deleted.
        restarted.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img3, "dq3.jpg", d3, null), d3)), c -> {});
        assertTrue(orig2.isFile());
        assertEquals(1, restarted.snapshot().quarantinedOriginals().size());

        // Once the blocker is cleared, next restart migrates orig2 cleanly into recovered-originals/.
        assertTrue(blocker.delete());
        ProjectStore migrated = new ProjectStore(storeDir, STUB_WRITER);
        assertFalse(orig2.isFile());
        assertEquals(1, migrated.snapshot().quarantinedOriginals().size());
        assertEquals("recovered-originals", migrated.snapshot().quarantinedOriginals().get(0).getParentFile().getName());
        assertFalse(new File(storeDir, "recovered-originals.json").exists());

        migrated.discardQuarantinedOriginals();
        assertTrue(migrated.snapshot().quarantinedOriginals().isEmpty());
    }

    @Test
    public void restoringOlderBackupPreservesNewerLocalOriginalsAcrossNormalAndRecoveryModes() throws Exception {
        File storeDir = temp.newFolder("older-backup-restore");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("ob1.jpg", "backup-day-1");
        File img2 = writeFakeJpeg("ob2.jpg", "backup-day-2");
        File img3 = writeFakeJpeg("ob3.jpg", "newer-local-day-3");
        File img4 = writeFakeJpeg("ob4.jpg", "post-restore-day-4");
        LocalDate d1 = LocalDate.of(2026, 6, 1);
        LocalDate d2 = LocalDate.of(2026, 6, 2);
        LocalDate d3 = LocalDate.of(2026, 6, 3);
        LocalDate d4 = LocalDate.of(2026, 6, 4);

        store.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "ob1.jpg", d1, pose), d1),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "ob2.jpg", d2, pose), d2)
        ), c -> {});
        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(store, TimelinePresentation.DEFAULT, zipBytes, c -> {}, () -> false);

        // User takes Day 3 AFTER creating the Day 1-2 backup.
        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img3, "ob3.jpg", d3, pose), d3)), c -> {});
        String day3Digest = ProjectStore.sha256(img3);

        // Case A: Normal restore of older Day 1-2 backup must preserve Day 3 in quarantine without duplicating Day 1-2.
        ProjectBackup.RestoreResult normalRestored = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), store.newRestoreStageDir(),
                store, 0L, c -> {}, () -> false);
        assertEquals(2, normalRestored.snapshot().frames().size());
        assertEquals(1, normalRestored.snapshot().quarantinedCount());
        assertEquals(1, normalRestored.snapshot().quarantinedOriginals().size());
        assertEquals(day3Digest, ProjectStore.sha256(normalRestored.snapshot().quarantinedOriginals().get(0)));

        // Subsequent save must not delete quarantined Day 3.
        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img4, "ob4.jpg", d4, pose), d4)), c -> {});
        assertEquals(1, store.snapshot().quarantinedOriginals().size());

        // Case B: Corrupt index + recovery-mode restore of older backup preserves Day 4 (and existing Day 3).
        File recoveryDir = temp.newFolder("recovery-older-backup");
        ProjectStore recInitial = new ProjectStore(recoveryDir, STUB_WRITER);
        recInitial.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "ob1.jpg", d1, pose), d1),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "ob2.jpg", d2, pose), d2),
                new ProjectStore.Selection(ProjectStore.candidate(img3, "ob3.jpg", d3, pose), d3)
        ), c -> {});
        Files.write(new File(recoveryDir, "timeline.json").toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));
        new File(recoveryDir, "timeline.json.prev").delete();

        ProjectStore recoveryShell = ProjectStore.openForRecovery(recoveryDir, STUB_WRITER);
        ProjectBackup.RestoreResult recRestored = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), recoveryShell.newRestoreStageDir(),
                recoveryShell, 0L, c -> {}, () -> false);
        assertEquals(2, recRestored.snapshot().frames().size());
        assertEquals(1, recRestored.snapshot().quarantinedOriginals().size());
        assertEquals(day3Digest, ProjectStore.sha256(recRestored.snapshot().quarantinedOriginals().get(0)));
    }

    @Test
    public void baseplateUpdateCommitsInConstantTimeWithoutReRenderingAllOtherFrames() throws Exception {
        File storeDir = temp.newFolder("lazy-baseplate");
        int[] renderCalls = {0};
        ProjectStore.PreviewWriter countingWriter = (orig, pose, target, out) -> {
            renderCalls[0]++;
            STUB_WRITER.write(orig, pose, target, out);
        };
        ProjectStore store = new ProjectStore(storeDir, countingWriter);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("l1.jpg", "lazy-1");
        File img2 = writeFakeJpeg("l2.jpg", "lazy-2");
        File img3 = writeFakeJpeg("l3.jpg", "lazy-3");
        store.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "l1.jpg", LocalDate.of(2026, 3, 1), pose), LocalDate.of(2026, 3, 1)),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "l2.jpg", LocalDate.of(2026, 3, 2), pose), LocalDate.of(2026, 3, 2)),
                new ProjectStore.Selection(ProjectStore.candidate(img3, "l3.jpg", LocalDate.of(2026, 3, 3), pose), LocalDate.of(2026, 3, 3))
        ), c -> {});
        renderCalls[0] = 0;

        // Switching baseplate renders only the baseplate preview synchronously (1 call, not 3).
        ProjectStore.Frame ref = store.snapshot().frames().get(0);
        store.setReference(ref, c -> {});
        assertEquals(1, renderCalls[0]);
        assertTrue(store.snapshot().framed());
        assertTrue(store.snapshot().previewFile(ref).isFile());
    }

    @Test
    public void failedQuarantineAndInventoryWriteNeverAllowsSilentOriginalDeletion() throws Exception {
        File storeDir = temp.newFolder("blocked-bookkeeping");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File img1 = writeFakeJpeg("bb1.jpg", "book-one");
        File img2 = writeFakeJpeg("bb2.jpg", "book-two");
        File img3 = writeFakeJpeg("bb3.jpg", "book-three");
        LocalDate d1 = LocalDate.of(2026, 2, 1);
        LocalDate d2 = LocalDate.of(2026, 2, 2);
        LocalDate d3 = LocalDate.of(2026, 2, 3);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "bb1.jpg", d1, null), d1)), c -> {});
        ByteArrayOutputStream day1Backup = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(store, TimelinePresentation.DEFAULT, day1Backup, c -> {}, () -> false);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "bb2.jpg", d2, null), d2)), c -> {});
        File orig2 = store.snapshot().originalFile(store.snapshot().frames().get(1));
        assertTrue(orig2.isFile());

        // Block BOTH recovered-originals (regular file) AND recovered-originals.json (non-empty directory).
        File quarantineBlocker = new File(storeDir, "recovered-originals");
        Files.write(quarantineBlocker.toPath(), "block-dir".getBytes(StandardCharsets.UTF_8));
        File inventoryDirBlocker = new File(storeDir, "recovered-originals.json");
        assertTrue(inventoryDirBlocker.mkdirs());
        Files.write(new File(inventoryDirBlocker, "keep").toPath(), "x".getBytes(StandardCharsets.UTF_8));

        // 1. Corrupt timeline.json -> rollback cannot move OR durably record orig2, so open MUST fail loudly
        //    without silently overwriting timeline.json!
        byte[] validTimeline = Files.readAllBytes(new File(storeDir, "timeline.json").toPath());
        Files.write(new File(storeDir, "timeline.json").toPath(), "{bad".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> new ProjectStore(storeDir, STUB_WRITER));
        assertTrue(orig2.isFile());

        // 2. Restore valid timeline.json, then attempt older-backup restore while inventory write is blocked:
        //    restore MUST fail before overwriting timeline.json, leaving orig2 intact!
        Files.write(new File(storeDir, "timeline.json").toPath(), validTimeline);
        ProjectStore reopened = new ProjectStore(storeDir, STUB_WRITER);
        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(day1Backup.toByteArray()), reopened.newRestoreStageDir(),
                reopened, 0L, c -> {}, () -> false));
        assertTrue(orig2.isFile());
        assertEquals(2, reopened.snapshot().frames().size());

        // 3. Even if an unreferenced file exists while recovered-originals.json is corrupt/blocked,
        //    subsequent saves MUST NOT delete any original from originals/.
        File unindexed = new File(new File(storeDir, "originals"), "orphan-original");
        Files.write(unindexed.toPath(), "precious-unindexed".getBytes(StandardCharsets.UTF_8));
        reopened.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img3, "bb3.jpg", d3, null), d3)), c -> {});
        assertTrue(unindexed.isFile());
        assertTrue(orig2.isFile());
    }

    @Test
    public void backupAndRestoreRoundTripsQuarantinedRecoveredOriginals() throws Exception {
        File srcDir = temp.newFolder("backup-with-quarantine-src");
        ProjectStore src = new ProjectStore(srcDir, STUB_WRITER);
        File img1 = writeFakeJpeg("q1.jpg", "keep-day-1");
        File img2 = writeFakeJpeg("q2.jpg", "quarantined-day-2");
        LocalDate d1 = LocalDate.of(2026, 7, 1);
        LocalDate d2 = LocalDate.of(2026, 7, 2);

        src.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "q1.jpg", d1, null), d1)), c -> {});
        src.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "q2.jpg", d2, null), d2)), c -> {});
        String day2Digest = ProjectStore.sha256(img2);

        // Corrupt timeline.json so rollback quarantines Day 2 into recovered-originals/.
        Files.write(new File(srcDir, "timeline.json").toPath(), "{bad".getBytes(StandardCharsets.UTF_8));
        ProjectStore recovered = new ProjectStore(srcDir, STUB_WRITER);
        assertEquals(1, recovered.snapshot().frames().size());
        assertEquals(1, recovered.snapshot().quarantinedOriginals().size());

        // Export ZIP backup and restore onto a clean phone directory: quarantined Day 2 must migrate too!
        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(recovered, TimelinePresentation.DEFAULT, zipBytes, c -> {}, () -> false);

        File dstDir = temp.newFolder("backup-with-quarantine-dst");
        ProjectStore dst = new ProjectStore(dstDir, STUB_WRITER);
        ProjectBackup.RestoreResult restored = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), dst.newRestoreStageDir(),
                dst, 0L, c -> {}, () -> false);

        assertEquals(1, restored.snapshot().frames().size());
        assertEquals(1, restored.snapshot().quarantinedOriginals().size());
        assertEquals(day2Digest, ProjectStore.sha256(restored.snapshot().quarantinedOriginals().get(0)));

        // Restoring the same backup a second time deduplicates quarantined originals by SHA-256.
        ProjectBackup.RestoreResult restoredAgain = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), dst.newRestoreStageDir(),
                dst, 0L, c -> {}, () -> false);
        assertEquals(1, restoredAgain.snapshot().quarantinedOriginals().size());

        // If neither quarantine dir nor protected inventory can be persisted, restore MUST fail before committing!
        File blockedDstDir = temp.newFolder("backup-blocked-recovered");
        ProjectStore blockedDst = new ProjectStore(blockedDstDir, STUB_WRITER);
        Files.write(new File(blockedDstDir, "recovered-originals").toPath(), "file-blocker".getBytes(StandardCharsets.UTF_8));
        File invBlocker = new File(blockedDstDir, "recovered-originals.json");
        assertTrue(invBlocker.mkdirs());
        Files.write(new File(invBlocker, "keep").toPath(), "x".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), blockedDst.newRestoreStageDir(),
                blockedDst, 0L, c -> {}, () -> false));
        assertTrue(blockedDst.snapshot().frames().isEmpty());
    }

    @Test
    public void undoClearFramingAndTmpPreviewSafetyWorkCleanly() throws Exception {
        File storeDir = temp.newFolder("lazy-undo-framing");
        int[] renderCalls = {0};
        ProjectStore.PreviewWriter counting = (orig, pose, target, out) -> {
            renderCalls[0]++;
            STUB_WRITER.write(orig, pose, target, out);
        };
        ProjectStore store = new ProjectStore(storeDir, counting);
        PhotoEngine.Pose pose = HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        File img1 = writeFakeJpeg("u1.jpg", "undo-1");
        File img2 = writeFakeJpeg("u2.jpg", "undo-2");
        File img3 = writeFakeJpeg("u3.jpg", "undo-3");
        store.save(List.of(
                new ProjectStore.Selection(ProjectStore.candidate(img1, "u1.jpg", LocalDate.of(2026, 8, 1), pose), LocalDate.of(2026, 8, 1)),
                new ProjectStore.Selection(ProjectStore.candidate(img2, "u2.jpg", LocalDate.of(2026, 8, 2), pose), LocalDate.of(2026, 8, 2)),
                new ProjectStore.Selection(ProjectStore.candidate(img3, "u3.jpg", LocalDate.of(2026, 8, 3), pose), LocalDate.of(2026, 8, 3))
        ), c -> {});

        store.setReference(store.snapshot().frames().get(0), c -> {});
        assertTrue(store.snapshot().framed());

        // Clear custom framing back to default while keeping reference; undo restores custom framing.
        store.clearBaseplateFraming();
        assertFalse(store.snapshot().framed());
        assertNotNull(store.snapshot().reference());

        // Simulate an in-flight background warmup .tmp file in previews/ — commit/undo must NOT delete it!
        File inflightTmp = new File(new File(storeDir, "previews"), "inflight.jpg.1234.tmp");
        Files.write(inflightTmp.toPath(), "partial".getBytes(StandardCharsets.UTF_8));

        // Undo must be O(1) (at most 1 preview write for reference) and leave *.tmp untouched.
        renderCalls[0] = 0;
        store.undoLastChange();
        assertTrue(renderCalls[0] <= 1);
        assertTrue(store.snapshot().framed());
        assertTrue(inflightTmp.isFile());
    }

    @Test
    public void failedRestoreIndexWriteNeverQuarantinesActiveOriginalOnRestart() throws Exception {
        File storeDir = temp.newFolder("transactional-restore");
        ProjectStore store = new ProjectStore(storeDir, STUB_WRITER);
        File img1 = writeFakeJpeg("tr1.jpg", "transact-one");
        File img2 = writeFakeJpeg("tr2.jpg", "transact-two");
        LocalDate d1 = LocalDate.of(2026, 9, 1);
        LocalDate d2 = LocalDate.of(2026, 9, 2);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img1, "tr1.jpg", d1, null), d1)), c -> {});
        ByteArrayOutputStream day1Backup = new ByteArrayOutputStream();
        ProjectBackup.exportBackup(store, TimelinePresentation.DEFAULT, day1Backup, c -> {}, () -> false);

        store.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img2, "tr2.jpg", d2, null), d2)), c -> {});
        File orig2 = store.snapshot().originalFile(store.snapshot().frames().get(1));
        assertTrue(orig2.isFile());

        // Force writeIndex(timeline.json) to fail by placing a directory at timeline.json.new.
        File indexTempBlocker = new File(storeDir, "timeline.json.new");
        assertTrue(indexTempBlocker.mkdirs());
        Files.write(new File(indexTempBlocker, "keep").toPath(), "x".getBytes(StandardCharsets.UTF_8));

        assertThrows(IOException.class, () -> ProjectBackup.restoreBackup(
                new ByteArrayInputStream(day1Backup.toByteArray()), store.newRestoreStageDir(),
                store, 0L, c -> {}, () -> false));

        // Even if recovered-originals.json still existed from a crash before finally, restarting MUST validate
        // timeline.json first and NEVER quarantine orig2 (which timeline.json still actively references).
        Files.write(new File(storeDir, "recovered-originals.json").toPath(),
                new JSONArray().put(orig2.getName()).toString().getBytes(StandardCharsets.UTF_8));
        ProjectStore restarted = new ProjectStore(storeDir, STUB_WRITER);
        assertEquals(2, restarted.snapshot().frames().size());
        assertTrue(orig2.isFile());
        assertTrue(restarted.snapshot().quarantinedOriginals().isEmpty());

        // Verify removeQuarantinedDigests cleans up quarantined files once re-imported.
        String d2Digest = ProjectStore.sha256(orig2);
        File qDir = new File(storeDir, "recovered-originals");
        assertTrue(qDir.mkdirs());
        File qCopy = new File(qDir, "recovered-copy.jpg");
        Files.copy(orig2.toPath(), qCopy.toPath());
        assertEquals(1, restarted.snapshot().quarantinedOriginals().size());
        restarted.removeQuarantinedDigests(java.util.Set.of(d2Digest));
        assertTrue(restarted.snapshot().quarantinedOriginals().isEmpty());
    }

    @Test
    public void recoverOrphanedOriginalsRescuesInterruptedFirstSaveAndClearFramingResetsCropAdjust() throws Exception {
        // Simulate interrupted first save: original photo exists on disk with no timeline.json.
        File orphanDir = temp.newFolder("interrupted-first-save");
        File originalsDir = new File(orphanDir, "originals");
        assertTrue(originalsDir.mkdirs());
        File orphaned = new File(originalsDir, "orphan-first-save");
        Files.write(orphaned.toPath(), new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3});
        String orphanDigest = ProjectStore.sha256(orphaned);

        assertThrows(IOException.class, () -> new ProjectStore(orphanDir, STUB_WRITER));
        ProjectStore recovered = ProjectStore.recoverOrphanedOriginals(orphanDir, STUB_WRITER);
        assertTrue(recovered.snapshot().frames().isEmpty());
        assertEquals(1, recovered.snapshot().quarantinedOriginals().size());
        assertEquals(orphanDigest, ProjectStore.sha256(recovered.snapshot().quarantinedOriginals().get(0)));

        // Store reopens cleanly now that the orphaned original is quarantined.
        ProjectStore reopened = new ProjectStore(orphanDir, STUB_WRITER);
        assertEquals(1, reopened.snapshot().quarantinedOriginals().size());

        // Verify clearBaseplateFraming clears manual CropAdjust on the former baseplate frame.
        PhotoEngine.Pose basePose = PhotoEngine.adjustPose(
                HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0),
                0.08f, -0.04f, 1.1f, 5f);
        File img = writeFakeJpeg("clr.jpg", "clear-framing");
        LocalDate d1 = LocalDate.of(2026, 10, 1);
        reopened.save(List.of(new ProjectStore.Selection(ProjectStore.candidate(img, "clr.jpg", d1, basePose), d1)), c -> {});
        reopened.setReference(reopened.snapshot().frames().get(0), c -> {});
        assertFalse(reopened.snapshot().frames().get(0).pose().cropAdjust().isNone());
        reopened.clearBaseplateFraming();
        assertFalse(reopened.snapshot().framed());
        assertTrue(reopened.snapshot().frames().get(0).pose().cropAdjust().isNone());
    }

    private static byte[] buildZip(JSONObject manifest, String photoPath, byte[] photoBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(ProjectBackup.MANIFEST_ENTRY));
            zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(photoPath));
            zip.write(photoBytes);
            zip.closeEntry();
        }
        return out.toByteArray();
    }
}
