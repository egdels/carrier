# Privacy policy

*Carrier for Android, macOS, Windows and Linux. Effective 29 December 2026. On Android the app shows this text under About Carrier.*

## Who is responsible

Carrier is free software, developed and published by Christian Kierdorf as a private, non-commercial project. The source code is at <https://github.com/egdels/carrier>. Questions about this policy go to christian.kierdorf@schliweb.de.

## The short version

Carrier is an e-mail client. It connects your device directly to your mail server. The developer runs no server in between and receives neither your mail nor your login data nor any other data from the app. There is no advertising, no analytics, no crash reporting and no tracking. No data is sold.

## Whom the app connects to

Each of these connections is encrypted with TLS. As with every connection, the other side sees your IP address.

- **Your mail server**, which you enter in the account: it receives your user name and password to log in, the mail you send, copies and drafts that are stored there, and what you do with mail, such as reading, marking, moving or deleting it. How it is handled there is covered by your provider's privacy policy.
- **The domain of your e-mail address**, when you set up an account or sending: the app asks it which mail servers belong to it. Only the name of the domain is transmitted, not your address.
- **The domain of a recipient**, only if you use OpenPGP, are writing or answering an encrypted message and have no key for the address yet: the app asks it for the public key (Web Key Directory). That domain learns which of its addresses is asked about.

Your device looks up the names of these servers through the DNS service of your network, as usual. The app never loads pictures or other content on the internet that a message refers to. A link opens in your browser only after a question.

## What recipients learn

A message you send contains what you write and attach, your name and address, the recipients, the time and a random identifier. The app names neither your device nor itself in it. Mail servers on the way may add your IP address. Without OpenPGP the mail servers involved can read the content.

## What is kept on your device

- **Mail, attachments of opened messages and drafts**, encrypted (AES-256-GCM), so that you can read and search them offline.
- **Account data**: servers, user name, password, your name, your addresses, your signature and accepted certificates. On Android all of it is encrypted. On a computer the passwords are in the system's key store, and the other account data is unencrypted in your user folder.
- **OpenPGP keys**, your own and those of others, encrypted.
- **Settings of the app**, unencrypted. They contain no mail and no account data.

Suggested addresses come from the mail you already have. Carrier does not access the contacts on your device. On Android all data of the app is excluded from backup and device transfer. Attachments you save are ordinary files in the place you choose.

## Notifications

On Android the app looks for new mail in the background only if you turn that on. The notification names the account and the number of new messages, and sender and subject only if you want it. On a locked screen it shows only the number if your device hides sensitive content there.

## Permissions on Android

- **Internet** and **network state**: to reach the mail server and to look again at once after the network has changed.
- **Notifications** and **run at startup**: to tell you about new mail, if you turn that on.
- **Biometrics**: for the app's own lock, if you turn it on. Android does the check; the app only learns whether it succeeded.
- **Hide overlay windows**: so that no other app can cover the questions Carrier asks.

## Deleting

- A message you delete from the trash is deleted for good by the server. On the device it leaves the list at once; its encrypted text may remain in a file of the app until that file is written anew.
- **Remove account** deletes the account with its password, mail and drafts from the device. On the server everything stays as it is. OpenPGP keys are deleted one by one under OpenPGP keys.
- On Android everything the app has stored goes with the app. On a computer the folder and the entries in the key store remain; remove the accounts there first and then delete the folder. It is `~/Library/Application Support/Carrier` on macOS, `~/.local/share/carrier` on Linux, and `%LOCALAPPDATA%\Schliweb\Carrier` on Windows.
- What is on your mail server you delete there or through your provider.

## Your rights

As the developer receives no data from the app, there is nothing the developer could give information about, correct or delete: the data is with you and your mail provider. If you write to the developer, your details are used only to answer you. If you download the app from a store or from GitHub, their privacy policy applies to the download.

## Changes

This policy changes when the behaviour of the app changes. The date above then changes too. Earlier versions are in the source code.
