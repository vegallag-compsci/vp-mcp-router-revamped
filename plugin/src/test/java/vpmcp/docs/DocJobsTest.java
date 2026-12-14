package vpmcp.docs;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.File;
import org.junit.jupiter.api.Test;

/** One running job per output; finished jobs can be replaced and are found by path. */
class DocJobsTest {

    private static DocJobs.Job job(String path) {
        return new DocJobs.Job(new File(path), 0, DocRequest.Source.PROJECT,
                DocRequest.Format.SITE, null, null);
    }

    @Test
    void aSecondJobForTheSameOutputWaitsForTheFirst() {
        DocJobs jobs = new DocJobs();
        DocJobs.Job first = job("out/P-site");
        assertNull(jobs.startOrRunning(first));
        assertSame(first, jobs.startOrRunning(job("OUT/./P-site")));
        assertSame(first, jobs.get(new File("out/P-site")));

        first.finished = true;
        DocJobs.Job second = job("out/P-site");
        assertNull(jobs.startOrRunning(second));
        assertSame(second, jobs.get(new File("out/P-site")));
    }

    @Test
    void differentOutputsRunSideBySide() {
        DocJobs jobs = new DocJobs();
        assertNull(jobs.startOrRunning(job("out/a.docx")));
        assertNull(jobs.startOrRunning(job("out/b.docx")));
    }
}
