# Third-party notices

The source in this repository is the project's own; parts of it come from KeepAKey, SambaLite and FindAPage
by the same author. The desktop packages contain, besides the app:

| Component | License |
|---|---|
| [OpenJDK](https://openjdk.org) runtime, as built by the JDK the package is made with | GPL-2.0 with the Classpath Exception |
| [OpenJFX](https://openjfx.io) (JavaFX) | GPL-2.0 with the Classpath Exception |
| [Bouncy Castle](https://www.bouncycastle.org/java.html) 1.87 (`bcpg`, `bcprov`, `bcutil`), for OpenPGP | Bouncy Castle Licence (as the MIT licence) |
| Microsoft C++ runtime files (Windows only, part of Java and JavaFX) | Microsoft Visual C++ Redistributable |

The Android app contains Bouncy Castle 1.87 as well, and nothing else from outside; its licence is in the app
as `META-INF/LICENSE.md`.

The license texts are in the folder `legal` of the runtime. This software is based in part on the work of the
Independent JPEG Group.

Only for building and testing: Gradle and its wrapper (Apache-2.0), JUnit 4 (EPL-1.0) and Hamcrest (BSD-3-Clause).
