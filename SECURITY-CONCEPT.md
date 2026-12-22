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
- **Links** can only be http, https or mailto. A mailto link opens a window for writing, with address and subject
  only; other recipients, text or files it names are left out. For the others the app asks before it opens one, names the real server (in ASCII, so
  that look-alikes show), and warns if the text names another one.
- **Attachments** can only be saved, not opened. They are marked as coming from the internet, as browsers do.

## The way to the server

- TLS from the first byte, 1.3 or 1.2, with the certificate and the name checked. There is no switch for less.
- If nobody known vouches for the certificate, its SHA-256 fingerprint is shown. Once accepted, only this very
  certificate is good; if it changes, the app stops and asks. Nothing, no password either, is sent before.
- If the certificate is good but for another server name, there is nothing to accept: the app says which names it is
  for, and proposes one only if it lies below the name that was entered or right above it. One beside it may be a stranger's.
- A server that had a certificate of an authority until now and shows one nobody vouches for is warned of like any
  other change.
- A refused password is not tried again by itself.
- The server's answers are limited in size as well.

## Sending

- By the same rules for TLS and certificates, on port 465. The password comes from the keychain.
- **To all or to nobody**: if the server refuses one address, the letter is not handed over, and the app names it.
- **Never twice by itself**: if the connection breaks after the whole letter was handed over, nobody can know whether
  it was sent. The app says just that and leaves the choice to you. Another try has the same `Message-ID`.
- **Answers** go where the letter asks for (`Reply-To`). If that is another address, it is said above the letter, and
  the full address stands in the window before anything is sent.
- **Nobody is left out silently**: what cannot be read for sure in the fields for addresses, a missing comma for
  example, is not sent.
- **Nothing can be smuggled in**: line breaks are removed from all that goes into a header, addresses are checked, and
  a command with a line break is not sent at all (`SendTest.nothingIsSmuggledIn`).
- **Blind copies** are in no letter that is sent, only in your own copy.
- **Little is told about you**: no name of the app or system, no name or address of the computer in the greeting, the
  time in UTC. Your mail server still sees your IP address and may write it into the letter.
- Files are read when they are attached. What is attached is what is sent.

- **Drafts** are kept on this computer like the letters, with AES-256-GCM, and deleted when the letter is sent or thrown
  away. One that was being sent when the app ended is marked: it may have arrived. A draft that is replaced on the
  server goes to the trash.
- **Addresses offered** always stand there in full, and those one has written to come first: anybody can write to you
  and call himself anything. They are taken from the letters when needed and kept nowhere.

## Moving and deleting

- **Fetching never changes anything**: it uses `EXAMINE` and `BODY.PEEK` only (`CollectorTest.readingChangesNothingThere`).
  Changes go over a connection of their own, and only when somebody asks for them.
- **For good is only deleted from the trash.** The core refuses it for every other folder, whatever the window asks.
- **A folder goes without its letters**: they are moved to the trash first, and the folder is deleted only when the
  server says that it is empty; if it does not get empty, it stays. IMAP cannot do both in one step: a letter that comes
  in within the moment between them would go with the folder. The inbox and the folders for sent letters, drafts, archive,
  spam and trash cannot be renamed or deleted, nor can one be deleted that has others in it.
- **Only the letters named**: `UID EXPUNGE` with their numbers, never `EXPUNGE`, which would take all others with it
  that some program has marked. A letter that came in meanwhile stays. A server that cannot do this is not asked to.
- **No mix-up**: before every change the folder's `UIDVALIDITY` is compared. If the numbers mean other letters by
  now, nothing is done.
- **Nothing is tried again by itself.** If the connection breaks in the middle, the app says so and looks at the
  server anew for what has become of it. Moving cannot lose a letter: it is copied first, or moved in one step.

## On this computer

- Letters, their search text and the opened ones are encrypted with AES-256-GCM. Every piece is bound to its place in
  its file, so changed or exchanged pieces are noticed.
- The key and the passwords are in the keychain of the system (macOS keychain, Windows DPAPI, Secret Service). If the
  keychain refuses, the app says so and stops; it does not throw the letters away.
- No debugger can attach through Java, and no memory is written to disk in a crash.

## What it does not protect from

- **Another program running as you**, or somebody at your unlocked computer.
- **The server**, and those of the recipients. They see all mail that is not itself encrypted.
- Without encryption: servers, user names, your name, address and signature (`accounts.properties`), and the number and
  sizes of files. Attachments you save are ordinary files.
- **A letter that takes over the reading process** cannot get out of it, but could see and falsify the letters the same
  process reads after it. The process is ended a minute after its last work, and a new one starts when needed. Letters that arrive and letters that are opened have a process each.
- **Notices of new mail** are kept by the system, unencrypted. They say only how many there are and in which account,
  unless you want sender and subject in them (menu *Accounts*).
- **Older files put back**: a file is bound to its name and its place, so none can be put in the place of another; and how
  far all had come is kept in the system's store when the app starts and ends. Older letters are thrown away and fetched
  anew, an older draft is offered with a warning. What was put back to a state between the last two of these moments, after
  a crash for example, is not noticed.
- **The settings** (`accounts.properties`) can be changed by whoever can write to the user's files, but the password is
  kept together with a hash of server, port, user, accepted certificate and sender address. If these differ, it is not
  used, the accepted certificates are forgotten, and the app says so. Names and the signature are not protected.
  On Windows the system's store is a file as well, which could be put back together with the others.
- **Pieces cut off the end** of a file of the store are not noticed, since a crash can do the same.
- **Deleted letters** leave the list at once, and the opened copy goes with them, but their encrypted text stays in the file until it is written anew.
- Passwords and letters are in memory while the app runs, and Java cannot erase them reliably.
- **Holes in Java and JavaFX.** The runtime is part of the package, so a new version of Java needs a new package.
- **Windows and Linux**: no sandbox yet; see README.
- `sandbox-exec` is marked as outdated by Apple. If it is gone one day, the app shows text only, as on other systems.
- Nobody but its author's tools has reviewed this code.
