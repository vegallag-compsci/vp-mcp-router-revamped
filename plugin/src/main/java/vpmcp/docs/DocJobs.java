package vpmcp.docs;

import java.io.File;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Generation jobs started since Visual Paradigm opened, by output path. A job outlives the
 * tool call that started it: VP's generators can run longer than an MCP request may wait, so
 * a later {@code check} call reads the same job.
 */
public final class DocJobs {

    /** One generator run. The generator thread sets {@code finished} and {@code error}. */
    public static final class Job {
        public final File target;
        public final long startedMillis;
        public final DocRequest.Source source;
        public final DocRequest.Format format;
        public final String docId;
        public final String docName;
        public volatile boolean finished;
        public volatile String error;

        public Job(File target, long startedMillis, DocRequest.Source source, DocRequest.Format format,
                String docId, String docName) {
            this.target = target;
            this.startedMillis = startedMillis;
            this.source = source;
            this.format = format;
            this.docId = docId;
            this.docName = docName;
        }
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    /** Registers a job unless one for the same output is still running; returns that one then. */
    public Job startOrRunning(Job job) {
        Job[] running = new Job[1];
        jobs.compute(key(job.target), (path, previous) -> {
            if (previous != null && !previous.finished) {
                running[0] = previous;
                return previous;
            }
            return job;
        });
        return running[0];
    }

    public Job get(File target) {
        return jobs.get(key(target));
    }

    static String key(File target) {
        // Windows paths are case-insensitive; one key per output either way.
        return target.getAbsoluteFile().toPath().normalize().toString().toLowerCase(Locale.ROOT);
    }
}
