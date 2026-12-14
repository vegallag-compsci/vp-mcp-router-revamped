package vpmcp.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Waiting for VP to finish writing: done only when fresh, non-empty and stable. */
class OutputWaiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    private OutputWaiter waiter(Runnable eachPoll) {
        return new OutputWaiter(now::get, millis -> {
            now.addAndGet(millis);
            eachPoll.run();
        }, 1000);
    }

    @Test
    void doneOnceTheFileStopsGrowing(@TempDir Path dir) throws Exception {
        File file = dir.resolve("out.docx").toFile();
        int[] polls = {0};
        OutputWaiter waiter = waiter(() -> {
            polls[0]++;
            try {
                if (polls[0] <= 3) {
                    Files.write(file.toPath(), new byte[polls[0] * 100]);
                }
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        OutputWaiter.Result result = waiter.await(file, System.currentTimeMillis(), 60_000, () -> true);
        assertTrue(result.done);
        assertEquals(300, result.bytes);
        assertEquals(1, result.files);
    }

    @Test
    void timesOutWhenNothingIsWritten(@TempDir Path dir) throws Exception {
        OutputWaiter.Result result = waiter(() -> { }).await(dir.resolve("never.docx").toFile(),
                System.currentTimeMillis(), 5_000, () -> true);
        assertFalse(result.done);
        assertEquals(0, result.bytes);
        assertTrue(result.waitedMillis >= 5_000);
    }

    @Test
    void staleOutputFromBeforeTheStartDoesNotCount(@TempDir Path dir) throws Exception {
        File file = dir.resolve("old.pdf").toFile();
        Files.write(file.toPath(), new byte[50]);
        assertTrue(file.setLastModified(System.currentTimeMillis() - 600_000));
        OutputWaiter.Result result = waiter(() -> { }).await(file, System.currentTimeMillis(), 5_000, () -> true);
        assertFalse(result.done);
    }

    @Test
    void foldersCountEveryFileInside(@TempDir Path dir) throws Exception {
        File site = dir.resolve("P-site").toFile();
        assertTrue(new File(site, "content").mkdirs());
        Files.write(site.toPath().resolve("index.html"), new byte[10]);
        Files.write(site.toPath().resolve("content/a.html"), new byte[15]);
        OutputWaiter.Result result = waiter(() -> { }).await(site, System.currentTimeMillis(), 60_000, () -> true);
        assertTrue(result.done);
        assertEquals(25, result.bytes);
        assertEquals(2, result.files);
    }

    @Test
    void notDoneWhileTheGeneratorIsStillRunning(@TempDir Path dir) throws Exception {
        File file = dir.resolve("site").toFile();
        assertTrue(file.mkdir());
        Files.write(file.toPath().resolve("index.html"), new byte[10]);
        boolean[] finished = {false};
        int[] polls = {0};
        OutputWaiter.Result result = waiter(() -> {
            if (++polls[0] == 5) {
                finished[0] = true;
            }
        }).await(file, System.currentTimeMillis(), 60_000, () -> finished[0]);
        assertTrue(result.done);
        assertTrue(polls[0] >= 5, "waited for the generator, not just a stable size");

        OutputWaiter.Result cut = waiter(() -> { })
                .await(file, System.currentTimeMillis(), 3_000, () -> false);
        assertFalse(cut.done);
        assertEquals(10, cut.bytes);
    }
}
