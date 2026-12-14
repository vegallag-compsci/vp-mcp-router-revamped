package vpmcp.docs;

import java.io.File;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Waits for Visual Paradigm to finish writing a generated document. The output counts as done
 * once the generator has returned, the output exists, was written after generation started,
 * and its size stayed the same for one poll. Runs off the EDT so Visual Paradigm keeps
 * painting while it writes.
 */
public final class OutputWaiter {

    /** Sleeps between polls; swapped out in tests. */
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** Outcome of a wait. */
    public static final class Result {
        public final boolean done;
        public final long bytes;
        public final int files;
        public final long waitedMillis;

        Result(boolean done, long bytes, int files, long waitedMillis) {
            this.done = done;
            this.bytes = bytes;
            this.files = files;
            this.waitedMillis = waitedMillis;
        }
    }

    private final LongSupplier clock;
    private final Sleeper sleeper;
    private final long pollMillis;

    public OutputWaiter(LongSupplier clock, Sleeper sleeper, long pollMillis) {
        this.clock = clock;
        this.sleeper = sleeper;
        this.pollMillis = pollMillis;
    }

    public static OutputWaiter system() {
        return new OutputWaiter(System::currentTimeMillis, Thread::sleep, 1000);
    }

    /**
     * @param startedMillis  when generation started; older output does not count
     * @param timeoutMillis  give up after this long, returning {@code done == false}
     * @param generatorDone  true once VP's generator call has returned
     */
    public Result await(File target, long startedMillis, long timeoutMillis,
            BooleanSupplier generatorDone) throws InterruptedException {
        long begin = clock.getAsLong();
        long lastSize = -1;
        while (true) {
            long[] stat = stat(target, startedMillis);
            long size = stat[0];
            boolean fresh = stat[2] == 1;
            if (generatorDone.getAsBoolean() && fresh && size > 0 && size == lastSize) {
                return new Result(true, size, (int) stat[1], clock.getAsLong() - begin);
            }
            lastSize = fresh ? size : -1;
            long waited = clock.getAsLong() - begin;
            if (waited >= timeoutMillis) {
                return new Result(false, fresh ? size : 0, fresh ? (int) stat[1] : 0, waited);
            }
            sleeper.sleep(pollMillis);
        }
    }

    /** Current state without waiting: {total bytes, file count, 1 when written since started}. */
    public static long[] stat(File target, long startedMillis) {
        long[] totals = new long[3];
        walk(target, startedMillis - 2000, totals);
        return totals;
    }

    private static void walk(File file, long freshAfter, long[] totals) {
        if (file.isFile()) {
            totals[0] += file.length();
            totals[1] += 1;
            if (file.lastModified() >= freshAfter) {
                totals[2] = 1;
            }
            return;
        }
        File[] children = file.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            walk(child, freshAfter, totals);
        }
    }
}
