# Quellen- und Uploadschutz für B2

## Bausteine und Verantwortungen

HttpSourcePolicy hält die explizite Hostfreigabe und technischen Abrufgrenzen. HttpHelper setzt sie für HTTP-Dateien und OGC-API-Features um. Der produktive Client prüft die DNS-Adressen sowohl vor jeder Anfrage als auch im DNS-Resolver des tatsächlichen Verbindungsaufbaus. Umleitungen werden manuell verfolgt und erneut geprüft. OGC-Folgeseiten teilen ein Byte-, Seiten- und Zeitbudget. Wiederholte Seitenziele werden zurückgewiesen. Fehlgeschlagene oder begrenzte Abrufe ergeben keinen erfolgreichen Teildatensatz.

Der Quellenclient benutzt direkte Routen. Ein entfernter Proxy könnte einen erlaubten Host selbst zu einer abweichenden privaten Adresse auflösen. Die vorhandene globale Proxykonfiguration wird deshalb für diesen Quellenclient nicht angewandt. Die Proxyfunktion des primären RestTemplate für KomMonitor-Aufrufe bleibt vorhanden. Proxy-only Quellnetze benötigen eine gesonderte, technisch gebundene Lösung. Dafür wird keine Sicherheitsgarantie behauptet.

Der primäre RestTemplate propagiert den angemeldeten Bearer ausschließlich unter der konfigurierten Data-Management-Basis. Schema, Host, effektiver Port und normalisierter Basispfad müssen passen. Ein externer Geocoder erhält diesen Bearer nicht. Automatische Redirects dieses Clients sind ausgeschaltet. Proxy-Zugangsdaten werden ausschließlich auf eine Authentifizierungsanforderung des konfigurierten Proxys geliefert und nicht als Header an Zielserver geschrieben.

Der Importer ermittelt den Eigentümer aus dem Principal des Servlet-Requests. Normale Uploads und freigegebene Analysedateien liegen in getrennten Verzeichnissen pro Eigentümer unterhalb der konfigurierten Dateiablage. Als Verzeichnisname dient SHA-256 über den UTF-8-codierten Principal-Namen. Uploadliste, FILE-Abruf für Dry-Run und Import, zielgebundene Analyse und Löschoperationen verwenden denselben Eigentümer. Eine fremde Referenz wird wie ein fehlender Dateiname behandelt. Ein zielgebundener Analyseabruf liefert in beiden Fällen HTTP 404. Außerhalb eines Requests muss der interne Aufrufer den bereits authentifizierten Eigentümer explizit übergeben, um auf dessen Dateien zuzugreifen.

Erreicht ein Aufruf ohne Principal den regulären Upload- oder Importendpunkt, teilt er die Ablage `anonymous` mit anderen anonymen Aufrufen. Diese Ablage ist vom Namensraum jedes authentifizierten Principals getrennt. Bei aktivierter Keycloak-Absicherung verlangt der HTTP-Filter eine Anmeldung. Die Analyse verlangt auch bei deaktiviertem Keycloak einen Principal und liefert sonst HTTP 401.

ShapeConverter begrenzt Anzahl, gesamte entpackte Bytes und Dekompressionsquote. Auch Inhalt in als Verzeichnis markierten ZIP-Einträgen zählt zum Budget. ZIP-Pfade werden normalisiert und gegen das neue Extraktionsverzeichnis geprüft. Doppelte Dateiziele werden nicht überschrieben. Die bestehende Umbenennung auf input-Dateien wird für einzelne Shapefile-Sätze beibehalten. Mehrere Dateien mit derselben erkannten Shapefile-Erweiterung im obersten Ordner werden dabei zurückgewiesen, statt still eine Datei auszuwählen. Eine neue Mehrsatz-Auswahl ist Aufgabe des Analysewegs. Die Extraktion räumt bei Fehlern rekursiv auf und liefert IOException statt eines fatalen Error. Der Konvertierungs-Cleanup läuft nach dem Featureiterator und auch bei Fehlern der Collection-Ermittlung.

## Technische Standardwerte

Alle folgenden Abruf-, Upload- und Archivwerte sind technische Schutzgrenzen und keine fachlichen B2-Prüfschwellen. Die Konfigurationsschlüssel verwenden das Präfix `kommonitor.importer.`.

- sources.allowed-hosts ist standardmäßig leer. Remotequellen sind bis zur expliziten Betreiberfreigabe gesperrt. Es gibt keine Wildcards.
- sources.allow-private-hosts ist standardmäßig leer. Nur ein zusätzlich darin exakt benannter, bereits erlaubter Host darf private, lokale oder spezielle Zieladressen verwenden. Diese Ausnahme ist für ausdrücklich vertrauenswürdige lokale Tests vorgesehen.
- sources.max-bytes beträgt 20971520. Das Budget zählt die vom Apache-Client gelieferten Antwortbytes nach dessen HTTP-Dekompression und schließt Antwortkörper von Umleitungen und alle OGC-Seiten ein. Es ist keine zusätzliche Zählung der komprimierten Bytes auf der Leitung.
- sources.timeout-seconds beträgt 30. Requests werden am gemeinsamen Termin abgebrochen. Einzelne DNS-Abfragen warten höchstens 5 Sekunden in einem auf vier Threads begrenzten Executor. Ein vom Betriebssystem noch laufender DNS-Aufruf kann nach Abbruch seinen Thread weiter belegen. Es wird keine harte Echtzeitgarantie über Betriebssystem- und JVM-Abbruchlatenzen gegeben.
- sources.max-pages beträgt 10, sources.max-redirects beträgt 3 je Seite. Eine OGC-Seite hat weiterhin den angefragten Dienstparameter limit=200. Daraus folgt keine garantierte Featurezahl des Fremddienstes.
- `release-ttl` beträgt `24h`. Die Frist beginnt mit der Bereitstellung. Wenn eine noch aktive Sitzung nach Ablauf erneut erfolgreich geprüft wird, stellt sie dieselben Bytes unter derselben Referenz wieder bereit.
- `max-released-files` beträgt `128`. Die globale Grenze zählt fertige Analysedateien aller Eigentümer, laufende Schreibvorgänge und abgelaufene Dateien, die für einen laufenden Import noch benötigt werden.
- archive.max-entries beträgt 100, archive.max-expanded-bytes beträgt 20971520 und archive.max-expansion-ratio beträgt 100.

Die private Ausnahme verlangt beide Hostlisten. HTTP und HTTPS sind erlaubt. URL-Zugangsdaten und Fragmente werden zurückgewiesen. Eingehende Authorization-, Cookie- und Proxy-Authorization-Header werden nicht an Quellen weitergegeben. Die vorhandene Multipart-Konfiguration mit 500 MB ist keine Zusage zur Verarbeitung dieser Dateigröße. Bei HTTP und OGC gilt bereits beim Einlesen das kleinere Budget aus sources.max-bytes und Analyse-Dateigrenze.

## Ablauf und Kompatibilität

Der reguläre Upload liefert den übergebenen Dateinamen oder den Originalnamen als FILE NAME. Ein erneuter Upload mit demselben Namen überschreibt die eigene Datei. Für Vorschaudateien ist das Format `analysis-<UUID>.<Formaterweiterung>` reserviert. Diese Dateien sind unveränderlich. Das Löschen oder Ablaufen einer Analysesitzung lässt ihre freigegebene Datei für Dry-Run und Endimport desselben Eigentümers bestehen.

Erreicht eine neue Freigabe die Kapazitätsgrenze, antwortet der Importer mit HTTP 429 und `RELEASE_QUOTA_EXCEEDED`. Die Meldung verweist auf den Ablauf bereitgestellter Dateien. Das Schließen einer Sitzung gibt keinen Dateiplatz frei. Beim Sitzungslimit pro Eigentümer oder Instanz liefert der Importer weiterhin HTTP 429 mit `ANALYSIS_REJECTED` und der Nachricht `Analysegrenze erreicht. Alte Analysen schließen.`. Die Bereinigung durchsucht die lokale Freigabeablage vor der Aufnahme neuer Dateien und alle 60 Sekunden. Abgelaufene Dateien verschwinden aus der Liste und sind für neue Abrufe gesperrt. Bereits laufende Importe behalten ihre Datei bis zum Abschluss. Schreibvorgänge veröffentlichen die Datei per atomarer Umbenennung. Nach einem Prozessneustart erfasst der nächste Bereinigungslauf auch verwaiste Schreibreste und abgelaufene Freigaben. Der Speicher ist für eine Importer-Instanz pro Ablage ausgelegt.

Gewöhnliche Uploads unterliegen der Multipart-Grenze des Servers und haben keine automatische Ablaufzeit. Beim Upgrade bleiben alte flache Dateien im Stamm der Ablage. Reguläre Dateien namens `uploads` oder `releases` verschiebt der Importer beim Start nach `legacy-<Zeitstempel>/<Originalname>`. Diese und alle übrigen flachen Altdateien sind über die API nicht mehr erreichbar. Die jeweiligen Eigentümer laden benötigte Dateien erneut hoch. [Upgrade-Hinweis](../README.md#upgrade-source-hosts-and-stored-files-breaking-change)

## Nachweise

Die Speicher- und Sitzungstests prüfen zwei Request-Identitäten, Sichtbarkeit in der Uploadliste, FILE-Abruf nach Sitzungslöschung, Ablauf, Kapazitätsgrenze und Bereinigung nach Neustart. HTTP- und OGC-Tests prüfen die Lesebudgets mit simulierten Antworten. Die Betriebsgrenzen gelten für den lokalen Speicher einer Instanz.
