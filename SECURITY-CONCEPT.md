# Security concept

## What comes from strangers

Anybody can send a letter, so every letter is taken for hostile.

- **Another process reads it.** Decoding, HTML and pictures are handled by a process of its own (`Worker`), which gets
  the bytes of a letter through a pipe and gives back text blocks and pixels. It gets no password, no key and no file
  name. On macOS it runs in a sandbox where everything is forbidden but reading Java's and the system's own files:
  no network, no files of the user, no writing, no other program. `WorkshopTest.theProcessIsShutIn` tries to break
  each of these. It is ended when it takes longer than 30 seconds.
- **Its answers are not trusted either.** Sizes and counts are limited, and texts, file names and links are cleaned
  again in the app (`Wire`).
- **No browser component.** The app draws the blocks itself. There is nothing that could run a script, and nothing is
  loaded from the internet, so a sender does not learn that a letter was read.
- **Hidden text** (`display:none`, tiny type) is left out. White text on white is shown.
- **Senders** are shown with their address, always; a name can be anything. Characters that turn the direction of
  text or cannot be seen are removed, also from file names.
- **Links** can only be http, https or mailto. The app asks before it opens one, names the real server (in ASCII, so
  that look-alikes show), and warns if the text names another one.
- **Attachments** can only be saved, not opened. They are marked as coming from the internet, as browsers do.

## The way to the server

- TLS from the first byte, 1.3 or 1.2, with the certificate and the name checked. There is no switch for less.
- If nobody known vouches for the certificate, its SHA-256 fingerprint is shown. Once accepted, only this very
  certificate is good; if it changes, the app stops and asks. Nothing, no password either, is sent before.
- If the certificate is good but for another server name, there is nothing to accept: the app says which names it is
  for, and proposes one only if it belongs to the same domain.
- A refused password is not tried again by itself.
- The server's answers are limited in size as well.

## On this computer

- Letters, their search text and the opened ones are encrypted with AES-256-GCM. Every piece is bound to its place in
  its file, so changed or exchanged pieces are noticed.
- The key and the passwords are in the keychain of the system (macOS keychain, Windows DPAPI, Secret Service). If the
  keychain refuses, the app says so and stops; it does not throw the letters away.
- No debugger can attach through Java, and no memory is written to disk in a crash.

## What it does not protect from

- **Another program running as you**, or somebody at your unlocked computer.
- **The server.** It sees all mail that is not itself encrypted.
- Without encryption: names and addresses of the servers and user names (`accounts.properties`), and the number and
  sizes of files. Attachments you save are ordinary files.
- **A letter that takes over the reading process** cannot get out of it, but could see and falsify the letters the same
  process reads after it. The process is ended a minute after its last work, and a new one starts when needed. Letters that arrive and letters that are opened have a process each.
- **Pieces cut off the end** of a file of the store are not noticed, since a crash can do the same.
- **Deleted letters** leave the list at once, but their encrypted text stays in the file until it is written anew.
- Passwords and letters are in memory while the app runs, and Java cannot erase them reliably.
- **Holes in Java and JavaFX.** The runtime is part of the package, so a new version of Java needs a new package.
- **Windows and Linux**: no sandbox yet; see README.
- `sandbox-exec` is marked as outdated by Apple. If it is gone one day, the app shows text only, as on other systems.
- Nobody but its author's tools has reviewed this code.
