# FEEDBACK — cose da leggere all'utente (domande, dubbi, test manuali)

File di comunicazione con l'utente (in italiano). Ogni dubbio o test necessario
viene annotato qui subito, senza bloccare il lavoro. Alla fine di ogni
milestone: riepilogo.

## Domande aperte

- (nessuna per ora)

## Test manuali richiesti

- **M8 (Dispositivo → App installate)**: connetti un iPad via USB (il Wi-Fi è bloccato dal bug lockdown), apri la schermata Dispositivo: l'elenco app si carica; attiva "Mostra sistema" e verifica che compariscano le app di sistema; seleziona 1-2 app tue → Disinstalla → conferma → l'app sparisce dall'iPad e dalla lista. Verifica anche il caso offline (dispositivo scollegato nel mezzo → errore in italiano).
- **M8 — decisione da confermare**: lo "spazio per app" non è fatto (nessuna API pubblica nei crate usati). Opzioni: (a) lasciarlo stare, (b) calcolare sommando i file del container via AFC (lento con app grosse), (c) investigare servizi privati. Quale preferisci?
- **M9 — scelta fatta (diversa dal piano, ma più solida)**: invece di far conteggiare a Rust "nuovo vs riusato" con reset settimanale locale, leggo `availableQuantity` che Apple stesso riporta nella lista App ID: cala solo quando viene creato un App ID *nuovo*, e Apple azzera la finestra ogni 7 giorni. Vantaggi: nessun conteggio locale da persistere, e intercetta anche gli App ID creati da Xcode o dal portale web. Il contatore totale del portale resta solo come fallback.
- **M9 (Conto → quota App ID)**: installa un'IPA mai installata prima → il contatore in schermata Account aumenta di 1 (in background, dopo l'installazione). Poi reinstalla la stessa app (stesso bundle id) → il contatore NON deve aumentare (App ID riusato). Se possibile verifica dopo ~7 giorni che si azzeri da solo.
- **M10 (i18n)**: imposta la lingua del telefono in inglese → tutte le schermate, snackbar, errori e messaggi di installazione devono essere in inglese; tornando in italiano → italiano. Verifica in particolare: schermata Dispositivo (card "Installed apps"), errori di pairing, quota App ID.
- **M10 — nota**: i log (console log nella schermata Installa e logcat) restano in italiano/inglese tecnico: non sono stringhe UI. Se un domani vuoi tradurli anche lì, dimmelo.
- **M11 (Libreria → badge "Installata")**: connetti l'iPad via USB (o Wi-Fi) e vai su App: le librerie presenti sul dispositivo mostrano "Installata su N disp."; toccalo vedi i nomi dei dispositivi. Poi disinstalla un'app dal pulsante della card (o dalla schermata Dispositivo) → il badge deve sparire. Riavvia l'app → il badge deve restare (cache persistita) fino al prossimo refresh. Nota: il badge è best-effort: se la lettura al connessione fallisce (es. dispositivo bloccato) resta l'ultimo valore connu.

## Note prese al 2026-12-09 (conferme utente)

- Punto 10: interpretazione (a)+(b) — rimuovere FakeSideloadCore/`-PuseFake` e i comportamenti simulati visibili.
- Punti 2/7: autorizzata l'aggiunta (non modifica) di metodi al contratto `SideloadCore`.
- Punto 4: da fare adesso.
- Ordine confermato: 1 → 7 → 3 → 9 → 2 → 4+5 → 6 → 8 → 10 (lo scraper del 5 per ultima).
- Punto 5: obiettivo = certificati enterprise "leakati" recenti (esign/ksign/p12) già in app; serve una fonte affidabile e sempre reperibile — da cercare SOLO dopo gli altri punti.
- Punto 6: supporto repo stile AltStore / esign / Scarlet.
- Punto 7: studiare i tool che sostituiscono iTunes e valutare le funzioni da portare.
- Punto 8: esportazione certificato per JIT-less (es. LiveContainer).
- Debug Wi-Fi: in sospeso per volontà dell'utente (evidenze in STATUS).
- Regole UI: sempre Material 3, ispirarsi alla UI attuale; la UI può essere rifatta da un altro agente → codice UI chiaro, ben commentato e strutturato.
