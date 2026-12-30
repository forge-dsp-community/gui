# Prüfsummen der Abhängigkeiten (#88)

`verification-metadata.xml` enthält die SHA-256 aller Dateien, die Gradle für die App lädt. Weicht eine ab oder fehlt
sie, bricht der Build ab.

Nach jeder Änderung an Plugins oder Abhängigkeiten neu erzeugen (im Wurzelverzeichnis, nach `npm run build`) und den
Unterschied prüfen:

```sh
GRADLE_USER_HOME=$(mktemp -d) gradle -p android --write-verification-metadata sha256 \
  testDebugUnitTest assembleRelease assembleDebug
```

Gradle trägt `aapt2` nur für das eigene System ein, die Einträge für die anderen beiden beim Aktualisieren von Hand
nachziehen.
