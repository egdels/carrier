# Carrier für Android: Ausgangslage, Ideen, Fallstricke

Stand: 22. Dezember 2026, Carrier 1.4.0 (`91af5e8`). Grundlage für den Beginn auf einem anderen Rechner; setzt keinen
früheren Chat voraus. Es gibt noch **keine Zeile Android-Code**, und `core` lief noch nie auf Android.

Kennzeichnung:
- **[belegt]** steht im Code, wurde gemessen oder steht in der Android-Dokumentation (Quellen am Ende)
- **[prüfen]** begründete Erwartung, muss auf Emulator oder Gerät nachgewiesen werden
- **[offen]** muss der Nutzer entscheiden

## 1. Worum es geht

Ein schneller, sicherer Mail-Client für den eigenen IMAP-Server. Die Desktop-App (JavaFX) ist fertig und im Einsatz.
Die Android-App soll denselben Kern benutzen.

Diese Grundsätze gelten weiter:

1. **Kein fremder Code** in allem, was Mails und Kennwörter sieht. Auf dem Desktop ist JavaFX die einzige Ausnahme,
   für OpenPGP auf beiden Bouncy Castle (seit Dezember 2026, vom Nutzer so entschieden): Der Build bricht ab, sobald
   etwas anderes in die App gerät.
2. **Jede Mail gilt als feindlich.** Ein eigener Prozess ohne Rechte zerlegt sie, und auch seine Antworten werden geprüft.
3. **TLS vom ersten Byte an**, 1.3 oder 1.2, ohne Schalter für weniger. Ein eigenes Zertifikat gilt per Fingerabdruck.
4. **Abrufen ändert nichts auf dem Server** (`EXAMINE`, `BODY.PEEK`). Geändert wird nur, was der Nutzer veranlasst.
5. **Nichts wird von selbst wiederholt**, was doppelt schaden kann: Senden, Verschieben, Löschen.
6. **Lokal liegt alles verschlüsselt** (AES-256-GCM), der Schlüssel beim System.
7. **Ehrliche Meldungen.** „Gesichert“ oder „Gesendet“ steht nur da, wenn es stimmt.
8. Kein Browser (`WebView`), nichts wird aus dem Internet nachgeladen.
9. GPL-3.0. Anmeldung mit Benutzername und Kennwort, kein OAuth.

Zuerst lesen: `README.md` (Umfang, Grenzen) und `SECURITY-CONCEPT.md` (was wogegen schützt).

## 2. Was schon da ist

| Teil | Inhalt | Für Android |
|---|---|---|
| `core` | IMAP, SMTP, TLS, MIME, HTML, Ablage, Suche, Entwürfe | übernehmen, mit den Anpassungen aus Abschnitt 4 |
| `desktop` | JavaFX-Oberfläche | nicht übernehmbar, aber Vorlage für das Verhalten |
| `core/src/testFixtures` | `Post`: nachgebauter IMAP-Server mit Störungen; in den Tests daneben ein SMTP-Server | für Tests übernehmen |

Die wichtigsten Klassen im Kern:

| Klasse | Aufgabe |
|---|---|
| `Collector` | Ein Konto: abrufen, IDLE, öffnen, verschieben, löschen, Ordner, senden. Der Haupteinstieg |
| `Collector.Listener` | `state`, `changed`, `arrived`; kommt aus **fremden Threads** |
| `Shelf`, `Sealed` | verschlüsselte Ablage samt Suche; Dateien, an die nur angehängt wird |
| `Cache` | geöffnete ganze Mails, höchstens 300 MB |
| `Drafts`, `Draft` | lokal gesicherte Entwürfe; Mail bauen, antworten, weiterleiten |
| `Digest`, `Letter`, `Html`, `Part` | Zerlegen. **Darf nur im abgeschotteten Prozess laufen** |
| `Wire` | Format zwischen den Prozessen; prüft und säubert auf der Empfängerseite noch einmal |
| `Tls`, `Links`, `Hosts`, `Clean` | Zertifikate, Link-Warnungen, Domainnamen, unsichtbare Zeichen |
| `Contacts` | Adressvorschläge aus den vorhandenen Mails |

Vorlagen für die App-Seite: `Desk` (Konten, Kennwörter, Schlüssel), `Workshop`/`Worker` (Prozess), `Writing` (Schreiben),
`Paper` (Anzeige), `Window` (Ablauf). Die Texte liegen in `texts_de.properties` und `texts.properties`.

**Schwesterprojekte als Vorlage**
- **KeepAKey** passt am besten: Java, `minSdk 28`, ganz ohne Abhängigkeiten. Übernehmenswert sind:
  - `app/build.gradle`: übersetzt den Kern in der App noch einmal, damit Lint fehlende Android-APIs meldet. Außerdem bricht der
    Build ab, sobald eine Abhängigkeit in die App gerät.
  - `CoreOnAndroid`: lässt die Kern-Tests ohne AndroidX auf dem Gerät laufen.
  - `Hardware`, `QuickUnlock`: Schlüssel im Android Keystore, auch mit Fingerabdruck.
  - `settings.gradle`: lässt `:app` weg, wenn kein Android-SDK da ist.
- **SambaLite**: Vordergrunddienst, Ausnahme vom Akku-Sparen. Nur als Lesevorlage; die App dort nicht ändern.
- **FindAPage**: Kotlin und Compose, `minSdk 35`. Zeigt den anderen Weg für die Oberfläche.

## 3. Entscheidungen vor dem ersten Code

| Frage | Vorschlag | Warum |
|---|---|---|
| Ältestes Android **[offen]** | **14 (`minSdk 34`)** | Dann fehlt dem Kern fast nichts, und die Desugaring-Bibliothek als Fremdcode entfällt. Hängt davon ab, welches Handy benutzt wird. Untergrenze ist 29, sonst fehlt TLS 1.3 |
| Oberfläche **[offen]** | Java mit Android-Views, ohne AndroidX | Wie KeepAKey, und Grundsatz 1 bleibt erhalten. Compose ist bequemer, bringt aber viele Bibliotheken in den Prozess, der Mails und Kennwörter sieht |
| Neue Mails im Hintergrund **[offen]** | Stufe 1: nur bei offener App. Stufe 2: regelmäßig. Stufe 3: IDLE auf Wunsch | Siehe 5.1; das ist die schwierigste Frage |
| Vertrieb **[offen]** | GitHub-Release oder Play Store | Play prüft Dauerdienst und Akku-Ausnahme, siehe 5.1 |
| Wie viel wird geholt **[offen]** | alle Kopfzeilen und Texte, mobil erst nach Rückfrage | Siehe 5.3 |
| Repository | dieselbe Codebasis, neues Modul `app` | Ein Kern, eine Fehlerbehebung |

## 4. Der Kern auf Android

### 4.1 Fehlende Java-APIs

`core` wird mit `release = 17` übersetzt. **Das heißt nicht, dass Android alles davon kennt.** Ohne die Lint-Prüfung fällt
es erst zur Laufzeit als `NoSuchMethodError` auf.

| Benutzt im Kern | Auf Android ab API |
|---|---|
| `System.getLogger` (`Drafts`) | **steht nicht in der Referenz**: ersetzen, z. B. durch eine kleine eigene Schnittstelle **[belegt]** |
| `HexFormat` (`Cache`, `Draft`, `Sealed`, `Tls`), `Stream.toList()` (viele Stellen) | 34 **[belegt]** |
| `String.strip`, `isBlank`, `stripTrailing`, `repeat`, `InputStream.readNBytes` | 33 **[belegt]** |
| `List.copyOf` / `List.of` | 31 / 30 **[belegt]** |
| `"TLSv1.3"` in `Tls.connect` | 29 **[belegt]** |

Mit `minSdk 34` bleibt davon nur `System.getLogger`. Die Liste ist nicht vollständig, maßgeblich ist Lint (`NewApi`).

`module-info.java` liegt in `core/src/main/java`. Wird der Ordner in der App noch einmal übersetzt, stört die Datei
voraussichtlich. KeepAKey hat sie deshalb in `core/src/module/java`. **[prüfen]**

### 4.2 Gleiche API, anderes Verhalten

Hier drohen die unangenehmsten Fehler, weil alles übersetzt und meist läuft. Alles **[prüfen]**:

- **TLS.** Android benutzt Conscrypt statt der Implementierung des JDK. `Tls` hat einen eigenen `X509ExtendedTrustManager` und
  verlässt sich für den Servernamen auf `setEndpointIdentificationAlgorithm("HTTPS")`.
  **Als Erstes testen:** Ein gültiges Zertifikat für einen anderen Namen *muss* abgelehnt werden. Dazu selbst signiert,
  geändert, abgelaufen, und dass vor der Zustimmung kein Kennwort gesendet wird.
- `isGoodElsewhere` ruft die Prüfung ohne Socket auf. Android kann das je nach Netzwerkkonfiguration ablehnen; dann fehlt der
  Hinweis, für welche Namen das Zertifikat gilt.
- **Eigene Zertifizierungsstellen**, die der Nutzer im System installiert hat, gelten für Apps nicht von selbst. Der Weg über den
  Fingerabdruck in Carrier funktioniert unabhängig davon.
- **Reguläre Ausdrücke.** Android benutzt ICU. `\p{L}`, `\b`, `\w` und Groß-/Kleinschreibung können abweichen.
- **Zeichensätze.** Namen wie `x-windows-949`, `windows-31j`, `GB18030` und ihre Tabellen können abweichen (`Codes`).
- **Normalisierung und Suche** (`Folded`): „koln“ muss „Köln“ finden, auch bei zerlegten Umlauten.
- **AES-GCM**: andere Implementierung, anderes Tempo.

Deshalb müssen **alle Kern-Tests auch auf Android laufen**, bevor eine Oberfläche entsteht. Hindernis: `Post` erzeugt sein
Testzertifikat mit `keytool` aus dem JDK, das gibt es auf dem Gerät nicht. Also das Zertifikat beim Bauen erzeugen und als
Testressource mitgeben. `*.p12` steht in `.gitignore`, und eingecheckte Schlüssel wären auch falsch.

### 4.3 Threads und Dateien

- **Nie einen Thread unterbrechen, der die Ablage liest.** Java schließt dann den `FileChannel` für alle anderen mit
  (`ClosedByInterruptException`). Auf Android ist die Gefahr größer: `Future.cancel(true)`, `shutdownNow()` und
  abgebrochene Coroutinen mit `runInterruptible` unterbrechen. Stattdessen den Merker `isOutdated` der Suche benutzen. **[belegt]**
- **Kein Aufruf des Kerns auf dem Haupt-Thread.** Netzwerk dort wirft eine Ausnahme, Dateizugriffe lassen die App stocken.
- `Collector` und `Shelf` gibt es **je Konto genau einmal**, im Prozess und nicht in der Activity. Sonst öffnen eine Drehung
  des Bildschirms oder ein zweites Fenster dieselben Dateien doppelt. Die Dateisperre der Desktop-App (`Desk`) gegen einen
  zweiten Start gehört ebenfalls dorthin.
- Der `Collector` kennt nur „läuft dauernd“. Für regelmäßiges Abrufen fehlt ihm ein **„einmal abgleichen, dann fertig“** mit
  Zeitgrenze und sauberem Ende. Das ist die größte nötige Erweiterung des Kerns. **[belegt]**

### 4.4 Speicher

Auf dem Desktop brauchten Abruf und Zerlegen jeweils rund 400 MB, solange viel zu tun war. Ein Handy gibt einer App deutlich
weniger. Zu überprüfen sind:

- `BATCH_BYTES` 4 MB und `BATCH_LETTERS` 100 je Runde: kleiner machen
- `LARGEST` 64 MB: ganze Mails liegen als `byte[]` im Speicher, beim Senden kommt Base64 dazu
- `Cache` 300 MB auf dem Gerät: kleiner, am besten einstellbar
- Anhänge zusammen höchstens 45 MB (`Writing`). Auf dem Handy eher weniger
- Alle `Entry` (Absender, Betreff, Vorschau) eines Kontos liegen im Speicher. Bei 24.000 Mails auf dem Desktop unproblematisch

## 5. Was auf Android grundsätzlich anders ist

### 5.1 Neue Mails im Hintergrund

Auf dem Desktop hält Carrier eine IDLE-Verbindung. Android lässt das nicht ohne Weiteres zu:

- Im Doze-Modus gibt es kein Netz, Wakelocks werden ignoriert, Jobs laufen nicht. **[belegt]**
- Regelmäßige Jobs laufen frühestens alle 15 Minuten, und der Zeitpunkt ist nicht garantiert. **[belegt]**
- Für Apps mit Ziel Android 12 oder höher startet ein Vordergrunddienst nicht aus dem Hintergrund, außer in Ausnahmen, etwa ohne
  Akku-Optimierung. **[belegt]**
- `dataSync` ist bei Ziel Android 15 oder höher auf **6 Stunden in 24** begrenzt und darf nicht beim Hochfahren starten.
  Für IDLE ungeeignet. **[belegt]**
- `remoteMessaging` ist laut Dokumentation für das Übertragen von Textnachrichten *zwischen Geräten* gedacht, passt also nicht. **[belegt]**
- `specialUse` ist der Auffangtyp. Im Play Store muss man ihn begründen, und er wird geprüft. **[belegt]**
- Die Ausnahme vom Akku-Sparen direkt anzufragen erlaubt Google Play nur in engen Fällen. Ob ein Mail-Client ohne FCM dazugehört, steht
  dort nicht ausdrücklich. **[belegt, offen]**
- Push über Google (FCM) bräuchte einen eigenen Dienst zwischen Mailserver und Google. Das widerspricht dem Konzept.

**Vorschlag in Stufen**
1. IDLE nur, solange die App offen ist. Beim Öffnen sofort abgleichen. Kein Dienst, keine Sonderrechte.
2. Regelmäßig über den `JobScheduler` des Systems. WorkManager ist AndroidX, also Fremdcode.
3. Auf Wunsch „Neue Mails sofort“: Vordergrunddienst `specialUse` mit dauerhaft sichtbarer Benachrichtigung und Ausnahme vom
   Akku-Sparen. Verständlich erklären, was es an Akku kostet, und auf echten Geräten messen. Manche Hersteller beenden solche
   Dienste trotzdem.

### 5.2 Netzwechsel

- Zwischen WLAN und Mobilfunk stirbt die Verbindung oft lautlos. Auf `ConnectivityManager`-Meldungen hören, dann `refresh()`,
  statt auf den Zeitablauf zu warten.
- IDLE wird im Kern alle 9 Minuten erneuert. Mobilfunknetze trennen stille Verbindungen teils früher. **[prüfen]**
- Bei einem Server im **eigenen Heimnetz**: Mit Ziel Android 17 (SDK 37) ist dafür die Berechtigung `ACCESS_LOCAL_NETWORK` nötig.
  Ohne sie erscheint nur ein Zeitablauf. Ein Server im Internet ist nicht betroffen. **[belegt]**

### 5.3 Datenmenge

- Der erste Abruf holt von **jeder** Mail bis zu 256 KB. Bei gut 24.000 Mails belegte das Ergebnis auf dem Mac 152 MB; über die Leitung
  geht erheblich mehr. Mobil deshalb nur nach Rückfrage.
- Der Abruf muss jederzeit abbrechen und weitermachen können. Das kann der Kern, neueste Mails zuerst.
- Die Suche entschlüsselt den gesamten Text. Auf dem MacBook: 5.000 Mails unter 0,1 s, 100.000 Mails 0,6 bis 1,1 s. Auf dem Handy
  messen, bevor beim Tippen gesucht wird.

### 5.4 Die App kann jederzeit enden

- **Entwürfe**: Der Desktop sichert 3 Sekunden nach einer Änderung. Auf Android zusätzlich **sofort in `onStop`**.
- **Senden** muss weiterlaufen, wenn der Nutzer die App verlässt. Stirbt sie dabei trotzdem, ist es genau der Fall `wasSending`:
  „Vielleicht schon gesendet“ anzeigen, **nie selbst noch einmal senden**. Auch ein `JobScheduler`-Neuversuch wäre ein
  doppelter Versand.
- **Rückgängig** und die Verzögerung bei „gelesen“ hängen auf dem Desktop am Fenster. Hier braucht es einen Platz außerhalb der Activity.

## 6. Sicherheit auf Android

### 6.1 Der abgeschottete Prozess

Statt `sandbox-exec` ein Dienst mit `android:isolatedProcess="true"`. Er läuft getrennt vom System, hat keine eigenen Rechte und ist nur
über die Service-Schnittstelle erreichbar **[belegt]**. Damit wäre Android besser geschützt als bisher Windows und Linux.

Fallstricke:
- **Binder überträgt nur etwa 1 MB.** Mails und Bilder daher über Pipes (`ParcelFileDescriptor`) schicken. Das Protokoll aus `Worker` und
  `Wire` arbeitet mit Datenströmen und passt unverändert. **[prüfen]**
- **`Application.onCreate` läuft auch in diesem Prozess.** Dort nichts öffnen: keine Ablage, keinen Schlüssel.
- `Worker` benutzt `ImageIO` und `java.awt`; beides gibt es nicht. Ersatz: `ImageDecoder` oder `BitmapFactory` *im
  abgeschotteten Prozess*, mit den Grenzen vorher (1600 × 6000, 120 Mio. Bildpunkte Quelle). Zurück gehen nur Bildpunkte.
- Zeitgrenze von 30 Sekunden und Beenden nach 1 Minute Ruhe übernehmen. Wie sich ein hängender isolierter Prozess sicher beenden lässt,
  muss man ausprobieren. **[prüfen]**
- Zwei Prozesse: einer für eintreffende, einer für geöffnete Mails (`bindIsolatedService`, ab API 29).
- `WorkshopTest.theProcessIsShutIn` nachbauen: Netz, Dateien der App und andere Dienste müssen wirklich scheitern.

### 6.2 Schlüssel und Kennwörter

- Einen Schlüssel im **Android Keystore** anlegen. Damit den 32-Byte-Datenschlüssel und die Kennwörter verschlüsseln und das Ergebnis im
  privaten App-Ordner ablegen. **Nicht** jede Datei direkt mit dem Keystore verschlüsseln: jeder Aufruf geht über Hardware und
  ist langsam, und `Sealed` braucht den Schlüssel als Bytes.
- Kennwort wie auf dem Desktop **an die Kontoeinstellungen binden** (`Desk.binding`).
- **Fehler beim Lesen und „kein Schlüssel vorhanden“ unterscheiden.** Wird im ersten Fall ein neuer Schlüssel angelegt, ist die ganze Ablage
  samt nicht gesendeter Entwürfe verloren. Dieser Fehler liegt auf Android nahe, weil Keystore-Aufrufe vorübergehend scheitern können.
- `setUnlockedDeviceRequired(true)` verträgt sich nicht mit Abrufen bei gesperrtem Bildschirm. KeepAKey setzt es außerdem erst ab
  Android 15, weil ältere Versionen solche Schlüssel gelegentlich verlieren.
- Fingerabdruck höchstens als Sperre der Oberfläche; an den Datenschlüssel gebunden, ginge kein Abruf im Hintergrund.
- Der Schutz gegen zurückgespielte Dateien (`Collector.mark`) ist zunächst entbehrlich, da andere Apps nicht an den privaten Ordner kommen:
  `null` übergeben.
- **`allowBackup="false"`** und passende `dataExtractionRules`: Der Keystore-Schlüssel wandert nicht mit, eine Sicherung wäre unlesbar.

### 6.3 Oberfläche und andere Apps

- **Mitteilungen**: standardmäßig nur Anzahl und Konto, Absender und Betreff nur auf Wunsch. Auf dem Sperrbildschirm privat. Ab Android 13
  braucht es eine Erlaubnis.
- **Links**: vor dem Öffnen fragen, echten Server in ASCII zeigen, bei abweichendem Text warnen (`Links`).
- **`mailto:` von anderen Apps**: nur Adresse und Betreff übernehmen, wie auf dem Desktop. Nie automatisch senden.
- **Anhänge** nur speichern, über den Auswahldialog des Systems (`ACTION_CREATE_DOCUMENT`). Namen kommen von Fremden (`Clean`).
- **Dateien anhängen**: `content://`-Inhalt sofort einlesen, der Zugriff verfällt später. Name und Größe der fremden App nicht glauben.
- Vorschaubild in der App-Übersicht und Bildschirmfotos: `FLAG_SECURE` anbieten **[offen]**.
- **Absenderadresse immer ganz zeigen**, gerade auf schmalen Bildschirmen. Auf dem Desktop schob ein sehr langer Name sie aus dem Bild.

## 7. Lehren aus der Desktop-Version

Alles hier ist wirklich passiert oder wurde im Review vom Dezember 2026 (37 Befunde, 8 schwer) gefunden. Der Kern enthält die
Korrekturen. Was die **Oberfläche** betrifft, muss die Android-App neu richtig machen.

**Schreiben und Senden (Oberfläche!)**
- Fehlt ein Komma, fielen Empfänger still weg. → vor dem Senden `Draft.unclear` prüfen; beim Einfügen Zeilenumbrüche in Kommas wandeln.
- Eine noch offene Mail wurde erneut zum Weiterschreiben angeboten und konnte doppelt gehen. → Buch führen, was offen ist.
- Nach dem Senden stand der alte Entwurf noch da. → Anzeige schließen, sobald er ersetzt oder gesendet ist.
- „Gesichert“ erschien, obwohl das Sichern scheiterte. → Ergebnis abwarten; sonst Fenster und Text behalten.
- Beim Weiterleiten fehlten Anhänge, wenn man schnell zur nächsten Mail wechselte. → an die Mail binden, nicht an die Auswahl.
- Gesendet, aber Kopie nicht abgelegt (`Collector.NoCopy`): eigener Fall. Kopie wiederholen (`copy`), **nicht** die Mail.
- Verbindung bricht nach der Übergabe ab (`Smtp.Unsure`): Es ist unbekannt, ob gesendet wurde. Genau das sagen.
- Ein Adressvorschlag muss die ganze angefangene Adresse ersetzen, nicht nur den Teil vor dem Cursor.
- Adressen mit ß in der Domain nicht über `java.net.IDN` umwandeln: Es macht daraus `ss`, also eine andere Domain (`Hosts`).

**Abgleich**
- Trennt der Server bei *einer* defekten Mail die Verbindung, darf das nicht das ganze Konto blockieren.
- Ordner können jederzeit anderswo gelöscht oder umbenannt werden, auch mitten im Abruf.
- UIDs gelten nur zusammen mit `UIDVALIDITY`. Vor jeder Änderung vergleichen, sonst trifft es fremde Mails.
- `EXPUNGE` ohne UIDs löscht auch, was andere Programme markiert haben. Nur `UID EXPUNGE`.
- Eine gerade eingetroffene Mail nicht als „gelöscht“ behandeln, nur weil sie auf der einen Verbindung noch unbekannt ist.
- Für Abrufen, Öffnen und Ändern gibt es getrennte Verbindungen. So wartet niemand auf den großen Abruf.

**Anzeige**
- HTML-Mails mit äußerer Schriftgröße 0 sind normal (Newsletter, Anmeldecodes) und erschienen leer.
- Viele große Bilder brauchen eine Gesamtgrenze: auf dem Desktop 40 Mio. Bildpunkte, auf dem Handy weniger.
- „Als Text“ muss man sehen: andere Schrift, und der Knopf heißt danach „Formatiert“.
- Hinweise wie „Rückgängig“ brauchen einen Knopf zum Schließen.

**Tempo und Speicher**
- Reguläre Ausdrücke einmal übersetzen, nicht je HTML-Element: 20,7 → 2,1 ms je Mail.
- Den Zerlege-Prozess bei Ruhe beenden. Das gibt den Speicher frei und wirft eine feindliche Mail hinaus.

**Tests**
- Nachgebaute Server waren zuerst zu freundlich. Störungen (`Post`: abgerissene Verbindung, verschwundene Ordner, unverlangte
  Meldungen) fanden die echten Fehler.
- Ein Test muss abwarten, bis auch Nacharbeiten fertig sind (Kopie, Entwurf verwerfen), sonst stört er den nächsten.

## 8. Vorgeschlagene Reihenfolge

1. **Gerüst**: Modul `app`, `google()` in `settings.gradle`, `local.properties` und Signaturdateien in `.gitignore` (fehlen dort noch). Ohne
   SDK muss der Desktop weiter bauen.
2. **Kern**: Lint `NewApi` ohne Befund, `System.getLogger` ersetzt. Der Desktop bleibt unverändert, seine Tests laufen weiter.
3. **Kern-Tests auf Emulator und Gerät**, TLS zuerst.
4. **Abgeschotteter Prozess** mit Ausbruchstest.
5. **Schlüssel und Konto**, dann Ordner, Liste, Lesen, Suche. Diese erste Version ändert nichts auf dem Server, so wie Carrier 1.0.0.
6. **Speicher, Akku und Suche messen**, mit erfundenen Mails in echter Menge.
7. Gelesen, Verschieben, Löschen. Danach Schreiben, Entwürfe, Senden.
8. Hintergrund Stufe 2, zuletzt Stufe 3.
9. Vor dem Alltagseinsatz ein kritisches Review wie bei 1.4.0.

OpenPGP ist seit Dezember 2026 da wie auf dem Desktop: derselbe Teil `pgp` mit Bouncy Castle 1.87, hier als Quelltext
mitübersetzt wie der Kern (`Keys` für alles, was mit Schlüsseln geschieht, `Seals` im Leseprozess). Die Schlüssel liegen
in `keys.bin`, verschlüsselt wie die Mails; ihre Kennwörter im Speicher, den der Schlüssel im Android-Keystore schützt.
In den abgeschotteten Leseprozess gehen sie nur mit einer Mail, die sie braucht (`Reader.OPEN_SEALED`). Der Kern kennt
nur `Envelope.Opener` und `Envelope.Sealer` und bleibt ohne fremden Code. Tests fragen nie das Netz nach Schlüsseln
(`carrier.keys=kept`). Gelernt: Androids reguläre Ausdrücke nehmen keine sehr großen Wiederholungszahlen.

Später: S/MIME, nur mit einer geprüften Bibliothek.

## 9. Einrichten auf dem anderen Rechner

- JDK 25 (25.0.5.1 oder neuer), dazu Android-SDK und Emulator oder Gerät. Gradle bringt das Projekt mit.
- KeepAKey baut mit dem Android-Gradle-Plugin 9.1.0, `compileSdk 36` und `targetSdk 36`. Ein brauchbarer Startpunkt.
- Zuerst `./gradlew test`. Dafür braucht es weder Android-SDK noch Mailserver.
- Konten, Kennwörter und Mails der Desktop-App **nicht** kopieren: Der Schlüssel liegt im Schlüsselbund des alten Rechners. Alles kommt neu
  vom Server.
- Die App meldet sich wie ein weiteres Mailprogramm an. „Gelesen“ und „gelöscht“ gleichen sich über den Server ab. Nur lokal gesicherte Entwürfe bleiben auf
  ihrem Gerät.

## 10. Absprachen für die Zusammenarbeit

Mit Claude auf dem anderen Rechner diese Datei zuerst lesen lassen; Chat und Notizen wandern nicht mit.

- **Der echte Mailserver ist tabu**, außer der Nutzer erlaubt es, dann am besten mit einem Testkonto. Tests laufen nur gegen
  nachgebaute Server. Kennwörter gibt der Nutzer selbst in der App ein, nie im Chat.
- **Nichts Privates ins Repository**: echte Servernamen, Adressen, IP-Adressen, Benutzerpfade, echte Mails. In Tests nur `example.org`.
  Vor jedem Commit den Diff darauf durchsuchen.
- Vor Commit, Push und Installation fragen.
- Gespräche auf Deutsch; Code, Kommentare und Commit-Nachrichten auf Englisch. Texte der App auf Deutsch und Englisch.
- `-Xlint:all -Werror` bleibt an. Jede Fehlerbehebung bekommt einen Test.
- Berichte nennen, was geprüft wurde und was nicht.

## Quellen zu Android (abgerufen am 22. Dezember 2026)

- [HexFormat](https://developer.android.com/reference/java/util/HexFormat), [Stream](https://developer.android.com/reference/java/util/stream/Stream),
  [String](https://developer.android.com/reference/java/lang/String), [InputStream](https://developer.android.com/reference/java/io/InputStream),
  [List](https://developer.android.com/reference/java/util/List), [System](https://developer.android.com/reference/java/lang/System),
  [SSLSocket](https://developer.android.com/reference/javax/net/ssl/SSLSocket)
- [Typen von Vordergrunddiensten](https://developer.android.com/develop/background-work/services/fgs/service-types),
  [Start aus dem Hintergrund](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start),
  [Zeitgrenzen](https://developer.android.com/develop/background-work/services/fgs/timeout)
- [Doze und App-Standby](https://developer.android.com/training/monitoring-device-state/doze-standby),
  [Regelmäßige Arbeit](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)
- [Berechtigung für das lokale Netz](https://developer.android.com/privacy-and-security/local-network-permission),
  [`isolatedProcess`](https://developer.android.com/guide/topics/manifest/service-element)
