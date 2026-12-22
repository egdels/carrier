# Carrier

Named after the carrier pigeon: an e-mail client for your own IMAP server: fast, encrypted on disk, and careful with what strangers send.

**On the server only that changes which you do here.** Fetching and searching change nothing there. A letter you have
looked at for a second is marked as read, one you have answered as answered.

- All folders of any number of accounts are kept on this computer, encrypted, and can be read offline.
- Search over everything while typing: parts of words, with or without umlauts and accents (`koln` finds *Köln*),
  words in quotes together.
- New mail in the inbox appears by itself (IMAP IDLE). With CONDSTORE and QRESYNC only what changed is fetched.
- HTML mail is shown without a browser: text, links, lists, tables and the pictures that came along. No scripts,
  no forms, nothing is loaded from the internet. *As text* shows it for selecting and copying.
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

## Limits

- Sending needs a server that takes TLS from the first byte (port 465), with the login of the IMAP server.
- Writing is plain text only; links in a letter that is quoted or passed on stand behind their words. All attachments
  together may have 45 MB. Going on with a formatted draft of another program makes plain text of it; the one before
  is then in the trash.
- On Windows new mail is not told.
- Moving, deleting and marking need the connection: nothing is kept for later. The server has to know `UIDPLUS`,
  or `MOVE` for moving (Dovecot and Cyrus do); without them nothing is moved or deleted. Not from one account to another.
- Login with user name and password only, no OAuth: Gmail and Microsoft 365 do not work.
- Tried on macOS 12 (Intel) and against the mail servers of its own tests. Windows and Linux are prepared, not tried.
  There the process that reads letters cannot be shut in yet; letters are shown as text only, without pictures.
- Only the first 256 KB of a letter are searched; text usually stands there, before what is attached.
  Attachments are not searched.
- Folders other than the inbox are looked into every ten minutes, or with *Check*.
- OpenPGP and S/MIME are not there: such letters show their encrypted or signed parts as attachments.
- The packages are not signed by Apple or Microsoft.

## Building

JDK 25.0.5.1 or newer. JavaFX is the only foreign code in the app.

    ./gradlew test                      # JUnit; needs no mail server and shows no window
    ./gradlew :desktop:run
    ./gradlew :desktop:appImage         # desktop/build/app
    ./gradlew :desktop:installer        # .dmg, .msi or .deb

`-Ptrial=<folder>` puts pictures of the window there; `:core:test --tests '*measure' -Pmeasure -i` measures the search.
`-Dcarrier.data=<folder>` keeps the data elsewhere, `-Dcarrier.passwords=memory` leaves the keychain alone.

`core` is plain Java 17 without a window, for an Android app later. `desktop` is the JavaFX app.

## License

[GPL-3.0](LICENSE)
