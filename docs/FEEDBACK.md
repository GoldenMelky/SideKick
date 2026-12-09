# FEEDBACK — cose da leggere all'utente (domande, dubbi, test manuali)

File di comunicazione con l'utente (in italiano). Ogni dubbio o test necessario
viene annotato qui subito, senza bloccare il lavoro. Alla fine di ogni
milestone: riepilogo.

## Domande aperte

- (nessuna per ora)

## Test manuali richiesti

- **M8 (Dispositivo → App installate)**: connetti un iPad via USB (il Wi-Fi è bloccato dal bug lockdown), apri la schermata Dispositivo: l'elenco app si carica; attiva "Mostra sistema" e verifica che compariscano le app di sistema; seleziona 1-2 app tue → Disinstalla → conferma → l'app sparisce dall'iPad e dalla lista. Verifica anche il caso offline (dispositivo scollegato nel mezzo → errore in italiano).
- **M8 — decisione da confermare**: lo "spazio per app" non è fatto (nessuna API pubblica nei crate usati). Opzioni: (a) lasciarlo stare, (b) calcolare sommando i file del container via AFC (lento con app grosse), (c) investigare servizi privati. Quale preferisci?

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
