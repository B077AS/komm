package komm.platform;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Operating-system checks. Same {@code os.name} rules as JNA's {@code Platform.isWindows()/isLinux()/isMac()},
 * which is all the app used JNA's Platform for — checking the OS no longer loads JNA.
 */
public final class OS {

    private static final String NAME = System.getProperty("os.name", "");

    private OS() {}

    public static boolean isWindows() { return NAME.startsWith("Windows"); }
    public static boolean isLinux()   { return NAME.startsWith("Linux") || NAME.startsWith("GNU/Linux"); }
    public static boolean isMac()     { return NAME.startsWith("Mac") || NAME.startsWith("Darwin"); }

    /**
     * The real Windows build number (e.g. 19045, 26100), via {@code ntdll!RtlGetVersion}, which,
     * unlike GetVersionEx, is not capped by the executable's compatibility manifest.
     *
     * @throws IllegalStateException off Windows or if the call fails
     */
    public static int windowsBuild() {
        if (!isWindows()) throw new IllegalStateException("not Windows: " + NAME.toLowerCase(Locale.ROOT));
        try (Arena arena = Arena.ofConfined()) {
            MethodHandle rtlGetVersion = Linker.nativeLinker().downcallHandle(
                    SymbolLookup.libraryLookup("ntdll", arena).find("RtlGetVersion").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS));
            // RTL_OSVERSIONINFOW: ULONG size, major, minor, build, platformId; WCHAR csd[128] (276 bytes)
            MemorySegment info = arena.allocate(276, 4);
            info.set(JAVA_INT, 0, 276);
            int status = (int) rtlGetVersion.invokeExact(info);
            if (status != 0) throw new IllegalStateException("RtlGetVersion failed: 0x" + Integer.toHexString(status));
            return info.get(JAVA_INT, 12);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("RtlGetVersion unavailable", t);
        }
    }
}
