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
- **Sending can be stopped**, and a server that takes nothing for a minute is left. Before the whole letter is handed
  over that means "not sent"; after it, nobody can know, and the app says that instead.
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
  keychain refuses, the app says so and stops; it does not throw the letters away. On macOS they are in one entry
  together, so that the system asks about it once and not for each; entries of their own from earlier
  versions are taken over into it and removed. Such an earlier version does not find them any more.
- No debugger can attach through Java, and no memory is written to disk in a crash.

## On Android

The same core, so everything above about strangers' letters, the way to the server, sending, moving and deleting holds
there as well. What differs:

- **The reading process** is a service that Android runs as an *isolated process*: no network, no files, no keys, no
  permissions. The app hands it the letter through a pipe and checks every answer anew.
- **The key** for everything kept on the device is an AES key of 256 bits made in the Android Keystore; it never leaves
  it, and where the device has secure hardware it is kept there. It wraps (AES-GCM) the key of the store and the
  passwords. Letters, drafts and opened letters are encrypted as on the computer: AES-256-GCM, a key per file derived
  with HMAC-SHA-256 from the store's key, the file's own number and its name, each piece bound to its place.
- **The accounts** (servers, user names, your name, address, signature, accepted certificates) are encrypted the same
  way on Android (`accounts.bin`). Only the three settings of the app itself are an open file.
- **Nothing goes into a backup** or onto another device; unencrypted traffic is switched off for the whole app.
- **TLS** 1.3 or 1.2, and with 1.2 only ECDHE with AES-GCM (BSI TR-02102-2); with 1.3 AES-GCM as well. This holds on the computer too.
  A server for which an authority vouched and which then shows a certificate nobody vouches for is shown as a warning.
- **The screen**: letters are in no screenshot, no recording and not in the overview of the apps, unless you allow it.
  No other app can lay a window over the app or its questions. The keyboard is asked not to learn from what is typed,
  and nothing is offered to a password manager.
- **A lock of its own**, if you want it: after a minute away and at every start the device's lock is asked for. It
  guards the screen only; the keys are not bound to it. Without a screen lock on the device the list says so.
- **The system's log** gets the kind of a problem, never what a server or a letter said.
- **In the background** nothing runs unless you ask for notices; then about every quarter of an hour, not with a low
  battery, and a large mailbox is not fetched over a network that is paid by the amount. A minute after the app has
  left the front, the connections are closed and the lists leave the memory.
- **Files from other apps** are only taken through the system's chooser (`content:`), never by a path.

Not on Android: the mark against older files put back (see below). An app's files cannot be written by other apps
there; who can, on a rooted or unlocked device, can do more than that.

## Cryptography at a glance

Nearly everything comes from the platform (Java on the computer, Android's own providers on the phone). OpenPGP
alone is done with Bouncy Castle, which the app brings along. The app has no cryptography of its own.

| For what | With what | Remarks |
|---|---|---|
| Connections to the servers | TLS 1.3 or 1.2; `TLS_AES_256_GCM_SHA384`, `TLS_AES_128_GCM_SHA256`; with 1.2 only ECDHE (ECDSA or RSA) with AES-256-GCM or AES-128-GCM | Chosen after BSI TR-02102-2. If the platform knows none of them, no connection is made. |
| Who the server is | The certificate chain and the name, checked by the platform against its authorities: those of the Java in the package on the computer, those of the system on Android. Or one certificate the user accepted, by its SHA-256 fingerprint | Whether a certificate was revoked is not asked (no CRL, no OCSP). |
| The key of the store | 256 bits from the platform's `SecureRandom` | On the computer kept in the keychain of the system. On Android wrapped with AES-256-GCM by a key that never leaves the Android Keystore. |
| A key for every file | HMAC-SHA-256 with the key of the store over a fixed word, 16 random bytes from the file's head and the file's name | One step of HMAC instead of HKDF: the key of the store is random already, so there is nothing to extract. |
| Letters, search text, drafts, opened letters, accounts on Android | AES-256-GCM, a random nonce of 96 bits and a tag of 128 bits for every piece; the piece's place in the file is authenticated with it | Random nonces are good for 2^32 pieces under one key; every file has its own key and holds far fewer. |
| Fingerprints, what a password was kept for, attachments of a draft | SHA-256 | |
| Logging in | The password, inside TLS only (`LOGIN`, `AUTH PLAIN`) | No SCRAM, no OAuth. |
| Letters themselves, on the computer | OpenPGP as PGP/MIME with Bouncy Castle 1.87: what was encrypted to one's own key is opened, signatures are checked against the keys read in | Opened only if the letter is protected against changes (MDC or AEAD); the outdated kind without is refused, because its text could have been arranged by somebody else (EFAIL). A letter that came encrypted is opened anew every time and never kept readable, not for searching either. A signature only says which key signed; the letter says so if that key does not name the sender, and whose key it is the user has to compare by its fingerprint. Not asked: whether a key was revoked elsewhere, no key servers. Sending: signed with the key of the address the letter is from, encrypted to the keys of all it goes to and to one's own, in a kind that notices changes (AEAD where every key says it can, else with MDC); a letter that is to be encrypted is not sent, kept as a draft or copied in any other way, and not at all if a key is missing or somebody gets a blind copy. Keys are chosen by the address they name, among those the user has read in: reading in a key is saying whose it is. The subject and the addresses are not protected. Signing and encrypting is done in the app itself, not in the process that reads letters. No S/MIME. |
| Other people's OpenPGP keys | Read in from a file, or fetched from the domain of the address when an encrypted letter is written to it and no key is kept (Web Key Directory: HTTPS with the certificates the system trusts, TLS as the Java runtime sets it up, no redirects, at most 256 KiB, six seconds) | Only what names exactly that address, can be encrypted to and has not expired is kept, and of such a key only that name: a key can name anybody, and with its other names it would count as their key too. A name that reads as several addresses is nobody's. A private key is never taken. Such a key is as good as the domain and its certificate: whoever runs the domain, or gets a certificate for it, can offer a key of their own. The letter being written therefore says that a key was fetched, and its fingerprint, which can be compared. A key that is kept is never exchanged this way. The domain learns that somebody at this network address is about to write to that address, before the letter itself tells its mail server the same. For an answer that is encrypted it is asked as soon as the answer is opened, so the domain learns of it even if the answer is thrown away; where an answer goes was chosen by whoever sent the letter. Nothing in a letter that is only read starts such a question. `-Dcarrier.keys=kept` switches it off. |
| One's own OpenPGP keys | Kept in the store like the letters (AES-256-GCM), each with the protection by its password that it came with; the passwords are in the keychain of the system | Letters open without asking. The key and its password are handed to the process that reads letters only for a letter that is encrypted or signed; that process is shut in on macOS only. A letter that takes this process over could use the key while it is there, but has no way out to send anything. |
| Letters themselves, on Android | OpenPGP as on the computer, with the same code and the same Bouncy Castle 1.87 | The keys are kept like the letters (AES-256-GCM), their passwords in the store that a key in the Android Keystore protects. The key and its password are handed to the process that reads letters only for a letter that is encrypted or signed, and overwritten after it; that process is shut in by Android (`isolatedProcess`: no network, no files). A letter that takes it over could use the key while it is there, but has no way out to send anything. A key file is chosen in the system's own chooser and read once; the file itself stays where it was, which the app says. Other people's keys are fetched from their domains as on the computer. |

Not chosen by the app, but left to the platform: the groups for the key exchange and the kinds of signature in the
TLS handshake. They are not narrowed down to those of TR-02102-2, so that servers are not shut out.

What stays behind: on the computer the system may write memory of the running app to its swap file, which is as
protected as the disk is. Removing the app from the computer leaves its folder of (encrypted) data and its entries in
the keychain; on Android both go with the app.

## What it does not protect from

- **Another program running as you**, or somebody at your unlocked computer.
- **On Android: a rooted device, or one whose system is taken over**, and somebody with the unlocked device in hand
  if the app's own lock is off. The app does not check whether the device is rooted, and a managing organisation
  cannot set it up from afar (no managed configuration).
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
- **Windows and Linux**: no sandbox yet; see README. Of a letter only its text and its links are shown there; a link is
  checked and asked about as everywhere.
- `sandbox-exec` is marked as outdated by Apple. If it is gone one day, the app shows text only, as on other systems.
- Nobody but its author's tools has reviewed this code.
