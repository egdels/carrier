# Datenschutzerklärung

*Carrier für Android, macOS, Windows und Linux. Gültig ab 29. Dezember 2026. Auf Android zeigt die App diesen Text unter Über Carrier.*

## Wer verantwortlich ist

Carrier ist freie Software, entwickelt und veröffentlicht von Christian Kierdorf als privates, nicht kommerzielles Projekt. Der Quelltext steht unter <https://github.com/egdels/carrier>. Fragen zu dieser Erklärung beantwortet christian.kierdorf@schliweb.de.

## Kurz gesagt

Carrier ist ein E-Mail-Programm. Es verbindet Ihr Gerät direkt mit Ihrem Mailserver. Der Entwickler betreibt keinen Server dazwischen und bekommt weder Ihre Mails noch Ihre Zugangsdaten oder andere Daten aus der App. Es gibt keine Werbung, keine Statistik, keine Absturzberichte und keine Nachverfolgung. Daten werden nicht verkauft.

## Mit wem die App Verbindung aufnimmt

Jede dieser Verbindungen ist mit TLS verschlüsselt. Wie bei jeder Verbindung sieht die Gegenseite Ihre IP-Adresse.

- **Ihr Mailserver**, den Sie im Konto eintragen: Er bekommt Benutzername und Kennwort zur Anmeldung, die Mails, die Sie senden, Kopien und Entwürfe, die dort abgelegt werden, und was Sie mit Mails tun, etwa lesen, markieren, verschieben oder löschen. Für den Umgang damit gilt die Datenschutzerklärung Ihres Anbieters.
- **Die Domain Ihrer E-Mail-Adresse**, wenn Sie ein Konto oder den Versand einrichten: Die App fragt dort, welche Mailserver dazugehören. Übertragen wird nur der Name der Domain, nicht Ihre Adresse.
- **Die Domain eines Empfängers**, nur wenn Sie OpenPGP nutzen, eine verschlüsselte Mail schreiben oder beantworten und zu der Adresse noch kein Schlüssel vorliegt: Die App fragt dort nach dem öffentlichen Schlüssel (Web Key Directory). Dabei erfährt diese Domain, nach welcher ihrer Adressen gefragt wird.

Die Namen dieser Server löst Ihr Gerät wie üblich über den DNS-Dienst Ihres Netzes auf. Bilder und andere Inhalte, auf die eine Mail im Netz verweist, lädt die App nie. Ein Link öffnet sich erst nach einer Rückfrage in Ihrem Browser.

## Was Empfänger erfahren

Eine gesendete Mail enthält, was Sie schreiben und anhängen, Ihren Namen und Ihre Adresse, die Empfänger, die Uhrzeit und eine zufällige Kennung. Die App nennt darin weder Ihr Gerät noch sich selbst. Mailserver unterwegs können Ihre IP-Adresse ergänzen. Ohne OpenPGP können die beteiligten Mailserver den Inhalt lesen.

## Was auf Ihrem Gerät liegt

- **Mails, Anhänge geöffneter Mails und Entwürfe**, verschlüsselt (AES-256-GCM), damit Sie sie auch ohne Netz lesen und durchsuchen können.
- **Kontodaten**: Server, Benutzername, Kennwort, Ihr Name, Ihre Adressen, Ihre Signatur und angenommene Zertifikate. Auf Android sind sie alle verschlüsselt. Auf dem Computer liegen die Kennwörter im Schlüsselspeicher des Systems, die übrigen Kontodaten unverschlüsselt in Ihrem Benutzerordner.
- **OpenPGP-Schlüssel**, eigene und die anderer, verschlüsselt.
- **Einstellungen der App**, unverschlüsselt. Sie enthalten keine Mails und keine Kontodaten.

Vorgeschlagene Adressen stammen aus Ihren vorhandenen Mails. Auf die Kontakte des Geräts greift Carrier nicht zu. Auf Android sind alle Daten der App von Datensicherung und Geräteübertragung ausgenommen. Anhänge, die Sie speichern, sind gewöhnliche Dateien an dem Ort, den Sie wählen.

## Mitteilungen

Auf Android sieht die App nur dann im Hintergrund nach neuen Mails, wenn Sie das einschalten. Die Mitteilung nennt das Konto und die Zahl der neuen Mails, Absender und Betreff nur auf Ihren Wunsch. Bei gesperrtem Bildschirm zeigt sie nur die Zahl, wenn Ihr Gerät vertrauliche Inhalte dort verbirgt.

## Berechtigungen auf Android

- **Internet** und **Netzwerkstatus**: um den Mailserver zu erreichen und nach einem Netzwechsel gleich wieder nachzusehen.
- **Mitteilungen** und **Start nach dem Einschalten**: um neue Mails zu melden, wenn Sie das einschalten.
- **Biometrie**: für die Sperre der App, wenn Sie sie einschalten. Die Prüfung übernimmt Android; die App erfährt nur, ob sie gelungen ist.
- **Fremde Fenster ausblenden**: damit keine andere App die Fragen von Carrier überdeckt.

## Löschen

- Eine Mail, die Sie aus dem Papierkorb löschen, löscht der Server endgültig. Auf dem Gerät verschwindet sie sofort aus der Liste; ihr verschlüsselter Text kann noch in einer Datei der App stehen, bis diese neu geschrieben wird.
- **Konto entfernen** löscht das Konto samt Kennwort, Mails und Entwürfen vom Gerät. Auf dem Server bleibt alles, wie es ist. OpenPGP-Schlüssel löschen Sie einzeln unter OpenPGP-Schlüssel.
- Auf Android verschwindet mit der App alles, was sie gespeichert hat. Auf dem Computer bleiben der Ordner und die Einträge im Schlüsselspeicher; entfernen Sie dort zuerst die Konten und löschen Sie danach den Ordner. Er liegt unter macOS in `~/Library/Application Support/Carrier`, unter Linux in `~/.local/share/carrier` und unter Windows in `%LOCALAPPDATA%\Schliweb\Carrier`.
- Was auf Ihrem Mailserver liegt, löschen Sie dort oder über Ihren Anbieter.

## Ihre Rechte

Da der Entwickler keine Daten aus der App bekommt, kann er darüber keine Auskunft geben und nichts berichtigen oder löschen: Die Daten liegen bei Ihnen und Ihrem Mailanbieter. Schreiben Sie dem Entwickler eine Mail, verwendet er Ihre Angaben nur, um zu antworten. Laden Sie die App aus einem Store oder von GitHub, gilt für den Download deren Datenschutzerklärung.

## Änderungen

Diese Erklärung ändert sich, wenn sich das Verhalten der App ändert. Dann ändert sich auch das Datum oben. Frühere Fassungen stehen im Quelltext.
