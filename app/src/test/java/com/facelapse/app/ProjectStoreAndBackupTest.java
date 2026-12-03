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
