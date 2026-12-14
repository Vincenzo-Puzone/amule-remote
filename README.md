# aMule Remote

App Android per comandare aMule 3.2 tramite `amuleapi` (REST + eventi in tempo reale).

- Download: lista, pausa/riprendi, priorità, annulla/elimina, aggiungi link ed2k/magnet, pulisci completati
- Cerca: globale/locale/Kad, filtro per tipo, scarica risultati
- Server: elenco server eD2k, connetti, priorità, statico, aggiungi/rimuovi
- Stato: eD2k/Kad (nodi, utenti, file), velocità, connetti/disconnetti
- Notifiche di download completato: in tempo reale (servizio in primo piano) o ogni 15 minuti
- Indirizzi: IP (http, porta 4713), nomi `.ts.net` o domini propri (https, porta 443)

## Compilare

Serve l'SDK Android in `~/Android/Sdk` (platform 36, build-tools 36.0.0) e un JDK.
Niente Gradle:

    ./build.sh        # -> build/amule-remote.apk
    ./gen-icons.sh    # rigenera le icone da art/EMule_logo.svg (rsvg-convert + ImageMagick)

L'APK è firmato con `~/.android/amule-remote.keystore`: **tienine una copia**,
senza la stessa chiave gli aggiornamenti non si installano sopra la versione esistente.
La password del keystore non è nella repo: `build.sh` la legge da `$AMULE_KS_PASS`
oppure da `~/.android/amule-remote.keystore.pass` (salva anche questo file insieme al keystore).

## Licenza

Copyright (C) 2026 Vincenzo Puzone

Distribuito sotto la GNU General Public License v3.0: vedi [LICENSE](LICENSE).
