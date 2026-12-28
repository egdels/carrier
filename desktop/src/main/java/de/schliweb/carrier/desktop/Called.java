package de.schliweb.carrier.desktop;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Hears when another program asks for a letter to an address: a click on a mailto link in a browser. On macOS
 * the system tells the running app, or starts it and tells it then. JavaFX has nothing for that, and Java's
 * own way needs its other window toolkit in this process; so the system is asked directly, as in
 * {@link Protection}. If something of it does not work, the app goes on without.
 *
 * <p>Has to begin before JavaFX does: the system says what the app was started for while JavaFX starts.
 */
@SuppressWarnings("restricted") // only functions of the system, with their documented signatures
final class Called {
    /** Longer than this is no address with a subject. */
    static final int LONGEST = 2000;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final int GET_URL = 0x4755524c; // 'GURL': the class and the id of the event
    private static final int DIRECT = 0x2d2d2d2d; // '----': what the event is about

    private static volatile Consumer<String> listener;
    private static MethodHandle send;
    private static MethodHandle sendInt;
    private static MethodHandle setHandler;
    private static MethodHandle selector;
    private static MethodHandle classOf;
    private static MemorySegment hearer;
    private static MemorySegment hear;

    private Called() {}

    /** The link if it is one that may be followed, or null. */
    static String link(String said) {
        if (said == null || said.length() > LONGEST || !said.toLowerCase(Locale.ROOT).startsWith("mailto:")
                || said.chars().anyMatch(c -> c < ' ' || c == 127)) {
            return null;
        }
        return said;
    }

    /** From now on {@code to} hears the links, on a thread of the system's. */
    static void listen(Consumer<String> to) {
        listener = to;
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac")) {
            return;
        }
        try {
            Arena arena = Arena.global(); // the system keeps what it is given for as long as the app runs
            SymbolLookup objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", arena);
            SymbolLookup.libraryLookup("/System/Library/Frameworks/Foundation.framework/Foundation", arena);
            MemorySegment message = objc.findOrThrow("objc_msgSend");
            send = LINKER.downcallHandle(message, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
            sendInt = LINKER.downcallHandle(message, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
            setHandler = LINKER.downcallHandle(message, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT));
            selector = LINKER.downcallHandle(objc.findOrThrow("sel_registerName"), FunctionDescriptor.of(ADDRESS, ADDRESS));
            classOf = LINKER.downcallHandle(objc.findOrThrow("objc_getClass"), FunctionDescriptor.of(ADDRESS, ADDRESS));
            // An object of a class of its own, with one method for the link and one for the moment the app
            // is about to have started: what is set before that moment, the system replaces with its own.
            MemorySegment made = (MemorySegment) LINKER.downcallHandle(objc.findOrThrow("objc_allocateClassPair"),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)).invokeExact(named("NSObject"), arena.allocateFrom("CarrierCalled"), 0L);
            if (made.equals(MemorySegment.NULL)) {
                return;
            }
            MethodHandle add = LINKER.downcallHandle(objc.findOrThrow("class_addMethod"), FunctionDescriptor.of(JAVA_BYTE, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            hear = selector("hear:reply:");
            MemorySegment starting = selector("starting:");
            byte unused = (byte) add.invokeExact(made, hear, LINKER.upcallStub(MethodHandles.lookup().findStatic(Called.class, "hear",
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS), arena), arena.allocateFrom("v@:@@"));
            unused = (byte) add.invokeExact(made, starting, LINKER.upcallStub(MethodHandles.lookup().findStatic(Called.class, "starting",
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS), arena), arena.allocateFrom("v@:@"));
            LINKER.downcallHandle(objc.findOrThrow("objc_registerClassPair"), FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(made);
            hearer = (MemorySegment) send.invokeExact((MemorySegment) send.invokeExact(made, selector("alloc")), selector("init"));
            MemorySegment name = (MemorySegment) LINKER.downcallHandle(message, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS))
                    .invokeExact(named("NSString"), selector("stringWithUTF8String:"), arena.allocateFrom("NSApplicationWillFinishLaunchingNotification"));
            LINKER.downcallHandle(message, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)).invokeExact(
                    (MemorySegment) send.invokeExact(named("NSNotificationCenter"), selector("defaultCenter")),
                    selector("addObserver:selector:name:object:"), hearer, starting, name, MemorySegment.NULL);
            set();
        } catch (Throwable e) { // what a method handle may throw
            // goes on without
        }
    }

    private static MemorySegment selector(String name) throws Throwable {
        return (MemorySegment) selector.invokeExact(Arena.global().allocateFrom(name));
    }

    private static MemorySegment named(String type) throws Throwable {
        return (MemorySegment) classOf.invokeExact(Arena.global().allocateFrom(type));
    }

    private static void set() throws Throwable {
        MemorySegment manager = (MemorySegment) send.invokeExact(named("NSAppleEventManager"), selector("sharedAppleEventManager"));
        setHandler.invokeExact(manager, selector("setEventHandler:andSelector:forEventClass:andEventID:"), hearer, hear, GET_URL, GET_URL);
    }

    /** Called by the system when the app is about to have started. */
    @SuppressWarnings("unused")
    private static void starting(MemorySegment self, MemorySegment command, MemorySegment notification) {
        try {
            set();
        } catch (Throwable e) {
            // goes on without
        }
    }

    /** Called by the system with a link. Nothing may get out of here: it is the system's thread. */
    @SuppressWarnings("unused")
    private static void hear(MemorySegment self, MemorySegment command, MemorySegment event, MemorySegment reply) {
        try {
            MemorySegment about = (MemorySegment) sendInt.invokeExact(event, selector("paramDescriptorForKeyword:"), DIRECT);
            MemorySegment text = about.equals(MemorySegment.NULL) ? about : (MemorySegment) send.invokeExact(about, selector("stringValue"));
            MemorySegment bytes = text.equals(MemorySegment.NULL) ? text : (MemorySegment) send.invokeExact(text, selector("UTF8String"));
            if (bytes.equals(MemorySegment.NULL)) {
                return;
            }
            // read no further than a link may be long; a longer one is none
            MemorySegment most = bytes.reinterpret(4L * LONGEST + 1);
            int length = 0;
            while (length < 4 * LONGEST && most.get(JAVA_BYTE, length) != 0) {
                length++;
            }
            String link = link(new String(most.asSlice(0, length).toArray(JAVA_BYTE), java.nio.charset.StandardCharsets.UTF_8));
            Consumer<String> to = listener;
            if (link != null && to != null) {
                to.accept(link);
            }
        } catch (Throwable e) {
            // goes on without
        }
    }
}
