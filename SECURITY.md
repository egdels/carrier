# Security

## Reporting a hole

Please do not open a public issue. Use "Report a vulnerability" on this repository's
[Security page](https://github.com/egdels/carrier/security); only the maintainer sees it. Say which
version, which system and how to repeat it, with an invented letter. **Never send a real letter, a
password or a private key.**

This is a project of one person in their free time. You get an answer as soon as possible, as a rule
within two weeks. A fix is published together with a security advisory, and whoever reported it is named
if they want to be.

Only the newest version gets fixes. What the app protects, and what not, is in `SECURITY-CONCEPT.md`.

## Who learns of fixes

The apps speak to the mail servers of their accounts and, for OpenPGP keys, to the domains of addresses
one writes to; they never ask anybody for updates and cannot announce anything. Choose Watch, Custom,
Releases and Security alerts on GitHub. Releases that close a hole say so in their first line.

## If something goes wrong (for the maintainer)

**Before that.** The signing key, its passwords and its certificate are kept a second time, offline and in
another place. On GitHub the key is only in the environment `release`, which asks before every use,
accepts only `main` and tags `v*`, and lets nobody skip the question, administrators included. `main` and
the tags `v*` cannot be deleted or overwritten, and a tag that is made cannot be moved; releases cannot be
changed afterwards. That is all the rules do: whoever can write to the repository can still push to `main`,
make a tag and answer the question. This is one account, which has a second factor with recovery codes on
paper.

**A faulty release.** Mark it as a pre-release and write in its first line what is wrong and what to do.
Raise `appVersion` and release the correction; Android's number of the version follows from it. Never put another file under the same
version. If letters can get lost or be read by others, also publish an advisory.

**The signing key is stolen.** Delete the secrets on GitHub, end all sessions, change the password and
tokens, and look through the last runs, tags and releases. Publish an advisory that names the last
trustworthy version and its checksum. Make a new key, sign with a rotation from the old to the new one
(`apksigner rotate`; Android 9 and newer take it as an update) and change `app/certificate.sha256`. The old
key remains valid for whoever has it, so the advisory also says to install only from here. The same key
signs the maintainer's other apps: the same holds for them.

**The signing key is lost.** There can be no more updates: a new key needs a new installation. Say so in
the release and here. The letters are on the mail server and come again; accounts, passwords and OpenPGP
keys have to be entered again.

**The GitHub account is taken over.** Recover it with the codes. Until then nothing from here is to be
trusted. Afterwards compare every release with the local copies of `SHA256SUMS`.

**The maintainer is gone.** The letters are on the mail server, in the open formats every other program
reads. The source is free, so others can go on under another name and with another key.
