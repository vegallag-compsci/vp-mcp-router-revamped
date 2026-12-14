package vpmcp.vp;

import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import vpmcp.core.McpToolException;

/**
 * Runs one piece of Open API work on the Swing event dispatch thread and hands back its
 * result, for tools that run off the EDT ({@code runsOnEdt() == false}).
 */
public final class Edt {

    /** Work that touches the Open API. */
    public interface Work<T> {
        T run() throws Exception;
    }

    private Edt() {
    }

    public static <T> T call(Work<T> work) throws McpToolException {
        if (SwingUtilities.isEventDispatchThread()) {
            return run(work);
        }
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                try {
                    result.set(work.run());
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new McpToolException("Interrupted while waiting for Visual Paradigm.");
        } catch (InvocationTargetException dispatch) {
            failure.compareAndSet(null, dispatch.getCause());
        }
        Throwable thrown = failure.get();
        if (thrown instanceof McpToolException) {
            throw (McpToolException) thrown;
        }
        if (thrown != null) {
            throw new McpToolException(describe(thrown));
        }
        return result.get();
    }

    private static <T> T run(Work<T> work) throws McpToolException {
        try {
            return work.run();
        } catch (McpToolException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new McpToolException(describe(failure));
        }
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
