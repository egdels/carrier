package de.schliweb.carrier.desktop;

import java.io.File;
import java.util.List;

/**
 * Where a program of the system lies. Started by its name alone, the system would look for it: on Windows
 * first in the folder the app was started from, elsewhere wherever PATH says, which may name the current
 * folder. A file of that name lying there would be run in its place.
 */
final class Programs {
    private Programs() {}

    private static final List<String> USUAL = List.of("/usr/bin", "/bin", "/usr/local/bin");

    /** Windows' own program of that name; null if it is not where Windows has its programs. */
    static String ofWindows(String name) {
        String root = System.getenv("SystemRoot");
        File file = new File(root == null || root.isBlank() ? "C:\\Windows" : root, "System32\\" + name);
        return file.isAbsolute() && file.isFile() ? file.getPath() : null;
    }

    /** On Linux and the like: null if there is none. */
    static String find(String name) {
        return find(name, USUAL, System.getenv("PATH"));
    }

    /**
     * @param usual where it is looked for first
     * @param path what PATH says; of it only folders named in full count
     */
    static String find(String name, List<String> usual, String path) {
        List<String> folders = new java.util.ArrayList<>(usual);
        for (String one : path == null ? new String[0] : path.split(File.pathSeparator)) {
            if (new File(one).isAbsolute()) {
                folders.add(one);
            }
        }
        for (String folder : folders) {
            File file = new File(folder, name);
            if (file.isFile() && file.canExecute()) {
                return file.getPath();
            }
        }
        return null;
    }
}
