package komm.platform;

import javafx.application.Platform;
import javafx.stage.Stage;
import lombok.extern.slf4j.Slf4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.function.BooleanSupplier;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Gives memory back to the OS while the main window stays minimized and nothing real-time
 * (a call, a screen share) is running — the state a chat app spends most of its life in.
 *
 * <ol>
 *   <li>A full GC, which also shrinks the committed heap (MaxHeapFreeRatio).</li>
 *   <li>On Windows, {@code SetProcessWorkingSetSize(-1, -1)} (through FFM): the OS moves the
 *       process's resident pages to its standby list, where other programs can reuse them. Nothing
 *       is lost — whatever komm touches again (on restore) is soft-faulted straight back from
 *       standby, without disk I/O unless the memory was really needed elsewhere meanwhile.</li>
 * </ol>
 * Skipped during calls: their audio threads would fault their pages back in mid-stream.
 */
@Slf4j
public final class MemoryTrimmer {

    /** How long the window must stay minimized before trimming (a quick minimize/restore does nothing). */
    private static final long DELAY_MS = 5_000;

    private static long generation;

    private MemoryTrimmer() {}

    /**
     * @param busy true while trimming must not happen (in a call, sharing…). Evaluated on the FX thread.
     */
    public static void install(Stage stage, BooleanSupplier busy) {
        stage.iconifiedProperty().addListener((obs, was, iconified) -> {
            long gen = ++generation;
            if (!iconified) return;
            Thread.ofVirtual().name("memory-trim").start(() -> {
                try {
                    Thread.sleep(DELAY_MS);
                } catch (InterruptedException e) {
                    return;
                }
                Platform.runLater(() -> {
                    if (gen != generation || !stage.isIconified() || busy.getAsBoolean()) return;
                    Thread.ofVirtual().name("memory-trim").start(MemoryTrimmer::trim);
                });
            });
        });
    }

    private static void trim() {
        long before = Runtime.getRuntime().totalMemory();
        System.gc();
        long after = Runtime.getRuntime().totalMemory();
        boolean ws = OS.isWindows() && trimWorkingSet();
        log.info("[Memory] Minimized: heap {} → {} MB committed{}", before >> 20, after >> 20,
                ws ? ", working set trimmed" : "");
    }

    private static boolean trimWorkingSet() {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            MethodHandle getCurrentProcess = linker.downcallHandle(
                    kernel32.find("GetCurrentProcess").orElseThrow(), FunctionDescriptor.of(ADDRESS));
            MethodHandle setWorkingSet = linker.downcallHandle(
                    kernel32.find("SetProcessWorkingSetSize").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG));
            MemorySegment self = (MemorySegment) getCurrentProcess.invokeExact();
            // (SIZE_T)-1 for both bounds = "remove as many pages as possible".
            int ok = (int) setWorkingSet.invokeExact(self, -1L, -1L);
            return ok != 0;
        } catch (Throwable t) {
            log.debug("[Memory] Working set trim unavailable: {}", t.getMessage());
            return false;
        }
    }
}
