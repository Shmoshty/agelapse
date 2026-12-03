package com.facelapse.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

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
    public void backupAndRestoreRoundTripsFullProjectAndPresentation() throws Exception {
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
        File stageDir = temp.newFolder("backup-stage");
        ProjectStore dst = new ProjectStore(dstDir, STUB_WRITER);
        ProjectBackup.RestoreResult restored = ProjectBackup.restoreBackup(
                new ByteArrayInputStream(zipBytes.toByteArray()), stageDir, dst, c -> {}, () -> false);

        assertEquals(2, restored.snapshot().frames().size());
        assertEquals(reversed.get(0), restored.snapshot().frames().get(0).id());
        assertEquals(reversed.get(1), restored.snapshot().frames().get(1).id());
        assertTrue(restored.snapshot().customOrder());
        assertTrue(restored.snapshot().framed());
        assertEquals(180, restored.snapshot().dayStart());
        assertEquals(pose, restored.snapshot().frames().get(0).pose());
        assertEquals(customPres, restored.presentation());
        assertFalse(dst.canUndo());
    }
}
