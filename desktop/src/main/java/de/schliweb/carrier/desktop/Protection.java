package de.schliweb.carrier.desktop;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * What the systems offer against other programs of the same user, and against memory being written
 * to disk (from KeepAKey). If something of it does not work, the app goes on without.
 */
@SuppressWarnings("restricted") // only functions of the system, with their documented signatures
final class Protection {
    private static final String OS = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    private static final boolean IS_MAC = OS.startsWith("mac");
    private static final boolean IS_LINUX = OS.startsWith("linux");
    private static final Linker LINKER = Linker.nativeLinker();

    private Protection() {}

    /** No debugger looks into the memory, and a crash does not write it to disk. */
    static void start() {
        if (!IS_MAC && !IS_LINUX) {
            startWindows();
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            // setrlimit(RLIMIT_CORE, {0, 0}); both limits are 64 bits wide.
            MemorySegment none = arena.allocate(MemoryLayout.sequenceLayout(2, JAVA_LONG));
            int unused =
                    (int)
                            LINKER.downcallHandle(
                                            LINKER.defaultLookup().findOrThrow("setrlimit"),
                                            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS))
                                    .invokeExact(4, none);
        } catch (Throwable e) { // what a method handle may throw
            // goes on without
        }
        try {
            if (IS_LINUX) {
                // prctl(PR_SET_DUMPABLE, 0, 0, 0, 0)
                int unused =
                        (int)
                                LINKER.downcallHandle(
                                                LINKER.defaultLookup().findOrThrow("prctl"),
                                                FunctionDescriptor.of(
                                                        JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG,
                                                        JAVA_LONG, JAVA_LONG),
                                                Linker.Option.firstVariadicArg(1))
                                        .invokeExact(4, 0L, 0L, 0L, 0L);
            } else {
                // ptrace(PT_DENY_ATTACH, 0, 0, 0)
                int unused =
                        (int)
                                LINKER.downcallHandle(
                                                LINKER.defaultLookup().findOrThrow("ptrace"),
                                                FunctionDescriptor.of(
                                                        JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS,
                                                        JAVA_INT))
                                        .invokeExact(31, 0, MemorySegment.NULL, 0);
            }
        } catch (Throwable e) {
            // goes on without
        }
    }

    /**
     * Other programs of the same user may no longer look into the memory, only end the app and wait
     * for it. An administrator still can, and so can a program that is there before this one.
     */
    private static void startWindows() {
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32", arena);
            SymbolLookup security = SymbolLookup.libraryLookup("advapi32", arena);
            MemorySegment place = arena.allocate(ADDRESS);
            // The system may do everything, the owner only SYNCHRONIZE, PROCESS_TERMINATE and
            // PROCESS_QUERY_LIMITED_INFORMATION.
            int isMade =
                    (int)
                            LINKER.downcallHandle(
                                            security.findOrThrow(
                                                    "ConvertStringSecurityDescriptorTo"
                                                            + "SecurityDescriptorW"),
                                            FunctionDescriptor.of(
                                                    JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
                                    .invokeExact(
                                            arena.allocateFrom(
                                                    "D:P(A;;0x1fffff;;;SY)(A;;0x101001;;;OW)",
                                                    StandardCharsets.UTF_16LE),
                                            1,
                                            place,
                                            MemorySegment.NULL);
            if (isMade != 0) {
                MemorySegment rights = place.get(ADDRESS, 0);
                MemorySegment process =
                        (MemorySegment)
                                LINKER.downcallHandle(
                                                kernel.findOrThrow("GetCurrentProcess"),
                                                FunctionDescriptor.of(ADDRESS))
                                        .invokeExact();
                int unused =
                        (int)
                                LINKER.downcallHandle(
                                                security.findOrThrow("SetKernelObjectSecurity"),
                                                FunctionDescriptor.of(
                                                        JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))
                                        .invokeExact(process, 4, rights);
                MemorySegment unusedToo =
                        (MemorySegment)
                                LINKER.downcallHandle(
                                                kernel.findOrThrow("LocalFree"),
                                                FunctionDescriptor.of(ADDRESS, ADDRESS))
                                        .invokeExact(rights);
            }
            // WerSetFlags(WER_FAULT_REPORTING_FLAG_NOHEAP): a report of a crash without the memory.
            int unused =
                    (int)
                            LINKER.downcallHandle(
                                            kernel.findOrThrow("WerSetFlags"),
                                            FunctionDescriptor.of(JAVA_INT, JAVA_INT))
                                    .invokeExact(1);
        } catch (Throwable e) { // what a method handle may throw
            // goes on without
        }
    }
}
