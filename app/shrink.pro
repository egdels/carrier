# Nine tenths of the package were parts of Bouncy Castle nobody calls. They are left out, and nothing else is done:
# names stay as they are, so that a report of a crash can be read, and the code stays as it was compiled.
-dontobfuscate
-dontoptimize
-keep class de.schliweb.carrier.** { *; }
