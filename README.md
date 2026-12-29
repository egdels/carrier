# Carrier

Named after the carrier pigeon: an e-mail client for your own IMAP server: fast, encrypted on disk, and careful with what strangers send.

**On the server only that changes which you do here.** Fetching and searching change nothing there. A letter you have
looked at for a second is marked as read, one you have answered as answered.

- All folders of any number of accounts are kept on this computer, encrypted, and can be read offline.
- Search over everything while typing: parts of words, with or without umlauts and accents (`koln` finds *Köln*),
  words in quotes together.
- New mail in the inbox appears by itself (IMAP IDLE). With CONDSTORE and QRESYNC only what changed is fetched.
- HTML mail is shown without a browser: text, links, lists, tables and the pictures that came along. No scripts,
  no forms, nothing is loaded from the internet. Text can be selected
  and copied; *As text* shows it without formatting.
- Writing, answering (to one or all) and passing on with the attachments, as plain text with files. A letter goes to
  everybody it is for or to nobody, and it is never sent again by itself. The window stays until the server has said yes.
- What is being written is kept on this computer every few seconds, encrypted, and offered again after a crash. *Save*
  puts it into the folder for drafts on the server. Addresses are offered from the letters that are here, those one has
  written to first. A signature for each account.
- New mail is told by the system while the window is not in front, and the number of unread letters stands at the
  symbol in the Dock (macOS; on Linux with `notify-send`, without the number).
- Stars, dragging letters to a folder, and making, renaming and deleting folders. The letters of a deleted folder go to
  the trash.
- Deleting moves to the trash, moving to any folder of the account; one letter or many, with *Undo*. For good is only
  deleted from the trash, after a question.
- A link asks before it opens, and says where it really leads.
- TLS 1.3 or 1.2 only, never without. A certificate of your own is accepted once, by its fingerprint.

See [SECURITY-CONCEPT.md](SECURITY-CONCEPT.md) for what protects you, and what does not.

## On Android

The same core in an app for Android 14 and newer, with no foreign code but Bouncy Castle for OpenPGP: accounts, folders, the list, searching while
typing, reading (formatted or as text, with the pictures that came along), read and unread, stars, moving, the trash with
*Undo*, writing, answering, passing on, drafts and sending, and OpenPGP as on the computer (the keys under the
menu, “OpenPGP keys…”). It is begun and not released yet.

- Every letter is read in a process of its own that Android keeps away from the network, the files and the keys.
- The key for everything kept on the device is in the Android Keystore; letters, drafts and the accounts are encrypted
  with it, and nothing goes into a backup.
- Letters are in no screenshot and not in the overview of the apps unless you allow it, and the app can ask for the
  device's lock when it is opened (menu ⋮, *Notices and the screen*).
- Made to be used without sight too: every field and button is named for a screen reader, and type up to double size
  fits.
- New mail comes by itself while the app is open. If you want, the system lets it look about every quarter of an hour
  otherwise, and a notice says how many came; who wrote and about what only if you want that too, and never on a locked
  screen. Without this nothing runs in the background.
- What is being written is kept three seconds after a change and when the app leaves the front.

Not there yet: several letters at once, addresses offered while typing, making and renaming folders, sharing from other
apps into a letter, mail told at once (that would need a notice shown all the time). All attachments together may have
25 MB. Tried on emulators with Android 14 and 17 against the mail servers of its own tests, not on a telephone.

## Limits

- Sending needs a server that takes TLS from the first byte (port 465), with the login of the IMAP server.
- Writing is plain text only; links in a letter that is quoted or passed on stand behind their words. All attachments
  together may have 45 MB. Going on with a formatted draft of another program makes plain text of it; the one before
  is then in the trash.
- On Windows new mail is not told.
- Moving, deleting and marking need the connection: nothing is kept for later. The server has to know `UIDPLUS`,
  or `MOVE` for moving (Dovecot and Cyrus do); without them nothing is moved or deleted. Not from one account to another.
- Login with user name and password only, no OAuth. Microsoft accounts (Outlook.com, Hotmail, Microsoft 365) do
  not work and are not meant to: they would need OAuth and sending over STARTTLS. Gmail was not tried; it would need
  an app password.
- Tried on macOS 12 (Intel) and against the mail servers of its own tests. Windows has been tried in a virtual machine only,
  Linux not by hand. On both the process that reads letters cannot be shut in yet; letters are shown as text only, without pictures; links can be opened.
- Only the first 256 KB of a letter are searched; text usually stands there, before what is attached.
  Attachments are not searched.
- Folders other than the inbox are looked into every ten minutes, or with *Check*.
- OpenPGP (PGP/MIME) is there on the computer and on Android. Writing: a letter is signed with the key of the address it is from, and
  encrypted to the keys of all it goes to and to one's own, if one says so; an answer to a letter that came encrypted
  is encrypted from the start. If the key of somebody the letter goes to is missing, the domain of that address is asked
  for it (OpenPGP Web Key Directory, over HTTPS): what it offers for exactly this address is kept, and the letter says
  so with the fingerprint. A key that is kept is never exchanged that way, and no letter that comes in makes the app
  ask anybody. If a key is still missing the letter is not sent at all, never less protected than asked for.
  Drafts of such letters and the copies kept are encrypted in the same way. The subject and the addresses stay
  readable, as with every OpenPGP letter without protected headers; a letter with blind copies is not sent encrypted.
  Reading: letters encrypted to one of one's own keys are opened (every address may
  have its own, each with its own password), signatures
  are checked against keys one has read in, and the letter says which of that is the case. Not yet: OpenPGP inside the text of a letter instead of PGP/MIME, key servers, keys that come with a letter, handing out one's own public key. Not tried: keys that
  have expired or were revoked. Without a key of one's own for the address that answers, an answer to a letter
  that came encrypted quotes nothing of it, because it would go out readable. Encrypted letters are not found by searching their text.
- S/MIME is not there: such letters show their encrypted or signed parts as attachments.
- The packages are not signed by Apple or Microsoft.

## Building

JDK 25.0.5.1 or newer. JavaFX is the only foreign code in the app, and Bouncy Castle for OpenPGP: only in the part
`pgp`, which the Android app uses as well. The core stays without any.

    ./gradlew test                      # JUnit; needs no mail server and shows no window
    ./gradlew :desktop:run
    ./gradlew :desktop:appImage         # desktop/build/app
    ./gradlew :desktop:installer        # .dmg, .msi or .deb

**Releases.** Pushing a tag such as `v1.4.0` builds the packages for Android, Windows, Linux and macOS and puts
them on GitHub, see `.github/workflows/release.yml`; `v1.4.0-rc1` makes a pre-release. The key for signing the
Android app is in the environment `release` and never in the same job as the build. Only what is on `main` gets
signed, and only with the certificate in `app/certificate.sha256`. Every release has `SHA256SUMS` and a proof that
GitHub built the files from this repository:

    gh attestation verify <file> --repo egdels/carrier \
        --signer-workflow egdels/carrier/.github/workflows/release.yml --source-ref refs/tags/v<version>

The `.aab` of a release is the same app for Google Play, signed with the same key; it cannot be installed as it is.

What to do if something goes wrong with a release is in `SECURITY.md`.

`-Ptrial=<folder>` puts pictures of the window there; `:core:test --tests '*measure' -Pmeasure -i` measures the search.
`-Dcarrier.data=<folder>` keeps the data elsewhere, `-Dcarrier.passwords=memory` leaves the keychain alone.

On macOS the package is signed ad hoc. macOS knows such an app by its very bytes: after every new build it asks once
whether Carrier may read its entry in the keychain. `-PmacSign=<name>` signs with a certificate for code signing of
that name from the keychain instead. Only one issued by Apple (Developer ID) spares the question: a self-made one was
tried and does not, because the keychain also goes by a "partition" that only knows Apple's team ids.

`core` is plain Java 17 without a window. `desktop` is the JavaFX app, `app` the one for Android; it is built only
if `local.properties` names an Android SDK (`sdk.dir=…`), so that the desktop builds without one.

    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
    adb shell am instrument -w de.schliweb.carrier.test/de.schliweb.carrier.CoreOnAndroid    # the core's tests and the app's
    adb shell am instrument -e demo full de.schliweb.carrier.test/de.schliweb.carrier.CoreOnAndroid   # invented letters to look at

`-Pminified -PnotDebuggable` builds what is tested as a release is: without the parts of Bouncy Castle nobody calls
(`app/shrink.pro`).

`sh fastlane/shots.sh <emulator>` takes the pictures for the stores anew, in German and English; texts and pictures are
in `fastlane/metadata/android`.

See [ANDROID.md](ANDROID.md) for what is different there.

## Privacy

What the apps do with data: [PRIVACY.en.md](PRIVACY.en.md), [auf Deutsch](PRIVACY.de.md).

## License

[GPL-3.0](LICENSE)
