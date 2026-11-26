# eMule-Qt (ex aMule Remote)

App Android per comandare eMule-Qt tramite la sua API REST (`/api/v1`, porta 4711) con
avvisi in tempo reale dallo stream di eventi (`/api/v1/events?topics=downloads`).
Sostituisce la vecchia versione per aMule/amuleapi: stesso package e stessa firma.

- Accesso: indirizzo + chiave API fissa (`apiKey` in `preferences.yml`, sezione `webserver:`),
  inviata in `X-Api-Key`; niente login
- Download: lista, pausa/ferma/riprendi, priorità, annulla, pulisci completati, copia link ed2k,
  giudizio anti-fake di eMule-Qt
- Link: ed2k file → download, magnet → torrent, ed2k server/serverlist → server
- Cerca: automatica/server/globale/Kad, filtro per tipo, giudizio sui risultati, scarica
- Server: elenco eD2k, connetti, aggiungi/rimuovi, connetti al migliore
- Stato: eD2k/Kad (nodi, utenti, file), velocità, code, connetti/disconnetti
- Notifiche di download completato: in tempo reale (servizio in primo piano) o ogni 15 minuti
- Indirizzi: IP (http, porta 4711), nomi `.ts.net` o domini propri (https, porta 443)

## Compilare

Serve l'SDK Android in `~/Android/Sdk` (platform 36, build-tools 36.0.0) e un JDK.
Niente Gradle:

    ./build.sh        # -> build/amule-remote.apk
    ./gen-icons.sh    # rigenera le icone da art/EMule_logo.svg (rsvg-convert + ImageMagick)

L'APK è firmato con `~/.android/amule-remote.keystore`: **tienine una copia**,
senza la stessa chiave gli aggiornamenti non si installano sopra la versione esistente.
La password del keystore non è nella repo: `build.sh` la legge da `$AMULE_KS_PASS`
oppure da `~/.android/amule-remote.keystore.pass` (salva anche questo file insieme al keystore).
