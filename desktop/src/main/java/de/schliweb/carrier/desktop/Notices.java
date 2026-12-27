package de.schliweb.carrier.desktop;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Locale;

/** Tells of new letters by the means of the system. Called on JavaFX's thread, which is the main one of macOS. */
interface Notices {
    void show(String title, String body);

    /** How many are unread, at the app's symbol. */
    void badge(int count);

    Notices NONE = new Notices() {
        @Override
        public void show(String title, String body) {}

        @Override
        public void badge(int count) {}
    };

    static Notices forSystem() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            return os.contains("mac") ? new Mac() : os.contains("linux") ? new Linux() : NONE;
        } catch (RuntimeException | LinkageError e) {
            return NONE;
        }
    }

    /** Through the Objective-C runtime. Whether they are shown is set in the system's settings. */
    @SuppressWarnings("restricted")
    final class Mac implements Notices {
        private final MethodHandle getClass;
        private final MethodHandle selector;
        private final MethodHandle send;
        private final MethodHandle sendOne;

        Mac() {
            Linker linker = Linker.nativeLinker();
            SymbolLookup objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());
            SymbolLookup.libraryLookup("/System/Library/Frameworks/AppKit.framework/AppKit", Arena.global());
            var p = ValueLayout.ADDRESS;
            getClass = linker.downcallHandle(objc.findOrThrow("objc_getClass"), FunctionDescriptor.of(p, p));
            selector = linker.downcallHandle(objc.findOrThrow("sel_registerName"), FunctionDescriptor.of(p, p));
            MemorySegment message = objc.findOrThrow("objc_msgSend");
            send = linker.downcallHandle(message, FunctionDescriptor.of(p, p, p));
            sendOne = linker.downcallHandle(message, FunctionDescriptor.of(p, p, p, p));
        }

        private MemorySegment type(Arena arena, String name) throws Throwable {
            return (MemorySegment) getClass.invokeExact(arena.allocateFrom(name));
        }

        /** To nothing (nil) as well: then nothing happens. */
        private MemorySegment tell(Arena arena, MemorySegment whom, String what) throws Throwable {
            MemorySegment name = (MemorySegment) selector.invokeExact(arena.allocateFrom(what));
            return (MemorySegment) send.invokeExact(whom, name);
        }

        private MemorySegment tell(Arena arena, MemorySegment whom, String what, MemorySegment with) throws Throwable {
            MemorySegment name = (MemorySegment) selector.invokeExact(arena.allocateFrom(what));
            return (MemorySegment) sendOne.invokeExact(whom, name, with);
        }

        private MemorySegment string(Arena arena, String text) throws Throwable {
            return tell(arena, type(arena, "NSString"), "stringWithUTF8String:", arena.allocateFrom(text));
        }

        @Override
        public void show(String title, String body) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment center = tell(arena, type(arena, "NSUserNotificationCenter"), "defaultUserNotificationCenter");
                MemorySegment one = tell(arena, tell(arena, type(arena, "NSUserNotification"), "alloc"), "init");
                tell(arena, one, "setTitle:", string(arena, title));
                tell(arena, one, "setInformativeText:", string(arena, body));
                tell(arena, center, "deliverNotification:", one);
                tell(arena, one, "release");
            } catch (Throwable e) {
                System.getLogger("Notices").log(System.Logger.Level.WARNING, "cannot tell", e);
            }
        }

        @Override
        public void badge(int count) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment app = tell(arena, type(arena, "NSApplication"), "sharedApplication");
                tell(arena, tell(arena, app, "dockTile"), "setBadgeLabel:",
                        count == 0 ? MemorySegment.NULL : string(arena, String.valueOf(count)));
            } catch (Throwable e) {
                System.getLogger("Notices").log(System.Logger.Level.WARNING, "cannot count", e);
            }
        }
    }

    final class Linux implements Notices {
        @Override
        public void show(String title, String body) {
            try {
                // the body may hold markup there
                String plain = body.replace("&", "&amp;").replace("<", "&lt;");
                String program = Programs.find("notify-send"); // by its whole path, see there
                if (program == null) {
                    return;
                }
                new ProcessBuilder(List.of(program, "-a", "Carrier", "--", title, plain)).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException e) {
                // not there: then not
            }
        }

        @Override
        public void badge(int count) {}
    }
}
