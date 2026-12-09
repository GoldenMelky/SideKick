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
- **M11 (Libreria → badge "Installata")**: connetti l'iPad via USB (o Wi-Fi) e vai su App: le librerie presenti sul dispositivo mostrano "Installata su N disp."; toccalo vedi i nomi dei dispositivi. Poi disinstalla un'app dal pulsante della card (o dalla schermata Dispositivo) → il badge deve sparire. Riavvia l'app → il badge deve restare (cache persistita) fino al prossimo refresh. Nota: il badge è best-effort: se la lettura al dispositivo fallisce (es. dispositivo bloccato) resta l'ultimo valore noto.

- **M12 (multi-account) — nota tecnica**: i blob di sessione e lo stato Rust sono ora per-account (`sha256(email)`), ma la chiave anisette del vendor (`anisette_state`) resta GLOBALE: l'ultimo account che si connette sovrascrive lo stato anisette degli altri. Di norma è innocuo (lo stato anisette rigenera ticket per-sessione), ma è un limite da segnalare onestamente. Se dovessi osservar errori anisette cambiando account, la sistemazione sarebbe namespaciare anche quella chiave nel vault.
- **M12 (libreria certificati) — trade-off dichiarato**: la password del file `.p12` viene salvata cifrata nel vault Keystore accanto al payload, così la firma non richiede reinserirla. Il vault usa la stessa chiave Keystore del materiale: se per te è troppo, l'alternativa è chiedere la password a ogni installazione (dimmi e lo cambio).
- **M12 (identità di firma) — limite importante**: un certificato importato funziona SOLO se il profilo di provisioning del team include quel certificato (tipicamente account Apple Developer a pagamento con il certificato nel profilo). Con account GRATUITO il profilo Apple non conterrà mai il certificato importato e l'installazione fallirà alla validazione del profilo sul dispositivo (errore onesto, niente fallback silenzioso). Con account gratuito la firma automatica Apple resta l'unica via.
- **M12 (test su dispositivo)**: (1) accedi con UN account → riavvia → la sessione deve ripristinarsi (migrazione legacy automatica); (2) aggiungi un SECONDO account → in Account compare "Account registrati" → cambia account → l'account attivo cambia senza reinserire la password; (3) importa un `.p12` valido (con chiave) → compare nella card "Certificati di firma" con scadenza; importa una PEM → senza chiave; un `.p12` con password sbagliata → errore in italiano; un certificato scaduto → rifiutato; (4) seleziona un `.p12` con chiave per la firma → prova a firmare/installare (vedi limite account gratuiti sopra).
- **M12 — nota sui test**: il test "garbage input" di `CertImportTest` accetta sia BAD_FILE sia NO_CERT: a seconda del provider X.509 attivo nella JVM i byte non-parseabili possono generare eccezione o lista vuota. Non è un bug: entrambi sono rifiuti onesti.

- **M13 (app store) — nessuna sorgente preconfigurata**: l'app accetta qualsiasi URL di indice JSON in stile AltStore/Scarlet (array in cima o chiave `apps`/`data`/`results`/`items`; chiavi in camelCase o snake_case). Non ho inserito sorgenti di default perché non verificabili da qui (la ricerca web non funziona in questo ambiente): dimmi tu quali repo vuoi preconfigurare, oppure aggiungili tu dalla schermata Store (pulsante +).
- **M13 (icone)**: le `iconURL` dell'indice NON vengono scaricate: la libreria usa l'icona incorporata nell'IPA (più affidabile). Scelta deliberata.
- **M13 (test su dispositivo)**: (1) aggiungi una sorgente con URL non http → errore in italiano; (2) aggiungi un indice valido → "Aggiorna catalogo" mostra le app con versione e dimensione; (3) scarica un'app → snackbar "importata in libreria" e compare in App; (4) se l'indice dichiara uno sha256 sbagliato → errore "Verifica sha256 fallita" e niente import; (5) dentro la cartella dell'app importata c'è `store-origin.json` con la provenienza (non mostrata in UI, volutamente).
- **M13 (limite)**: il download ha un tetto di 512 MB e timeout 15s/60s (connessione/lettura): IPA più grandi o server lenti vengono rifiutati con errore onesto, non silenziosi.

- **M15 (export) — cosa viene esportato**: l'identità di firma Apple dell'account attivo (quella che `sign_only_app` userebbe senza certificato importato selezionato), come PKCS#12. La password è il machine id (convenzione vendor per l'import in AltStore/SideStore): viene mostrata nel dialog con pulsante "Copia" e NON viene salvata da nessuna parte — se la perdi, riesporta.
- **M15 (effetti sul portal)**: l'export usa lo stesso flusso della firma (`CertificateIdentity::retrieve` con comportamento `Revoke`): su account gratuiti può creare/ruotare il certificato da 7 giorni o revocare il più vecchio. È un'azione strettamente dell'utente, mai automatica né con retry.
- **M15 (da verificare da lì)**: l'import reale del .p12 in AltStore/SideStore/LiveContainer e il formato di `not_after` (Display di x509-cert, presumibilmente RFC3339). Piano di test: (1) loggato → Account → "Esporta .p12": dialog con account/seriale/scadenza/password; (2) "Copia" → snackbar; (3) salva col picker di sistema → .p12 leggibile; (4) importalo in AltStore su PC con la password copiata → deve funzionare; (5) riimporta il .p12 in SideKick stesso (Certificati → Importa) → round-trip; (6) non loggato → pulsante disabilitato.
- **M15 (LiveContainer)**: il .p12 è il formato standard che i tool citati consumano; SideKick NON inietta il certificato nei bundle delle altre app (spettativa del tool destinatario).

- **M16 (conseguenza)**: da ora in poi l'app ha UN solo core (quello reale). Eventuali test UI-isolati in futuro richiederanno test strumentali o build dedicate, non più un Fake nel codice di produzione.
- **M16 (nome fuorviante)**: il pulsante «Segna come attiva» nella schermata Dispositivo RESTA: despite del testTag/stringa con "simulate", invoca il core reale (`revealDeveloperMode`) — è un'azione vera, non una simulazione.
- **M16 (da verificare da lì)**: la schermata Dispositivo ora mostra solo le istruzioni di onboarding quando nessun iPad USB è connesso (niente più pulsanti per vedere la UI connessa a occhio). Piano: (1) senza device → empty state con i 3 step; (2) Account → Impostazioni avanzate: non più switch «Simula errori casuali»; (3) build di Release senza `-PuseFake` (l'flag non esiste più) → si avvia col core reale.

- **M14 (certificati enterprise) — avvertenza legale/tecnica**: i certificati dei repo pubblici (es. NexSideloading/certificates) sono certificati enterprise spesso leakati/condivisi: l'import è tecnicamente possibile, ma Apple li revoca frequentemente — al momento TUTTI i 20 certificati di quel repo sono marcati «Revoked» nel README, quindi la firma può fallire sul dispositivo. È zona grigia dei ToS Apple: la scelta è tua. SideKick aggiunge solo sorgenti che scegli tu: nessun default preconfigurato.
- **M14 (formati sorgente supportati)**: (a) URL di un repo GitHub (es. `https://github.com/NexSideloading/certificates`) → elenco via tree API GitHub, ogni `<org>/<org>.p12` ha il `password.txt` accanto (convenzione di quel repo); (b) indice JSON generico lenient (stile M13: chiavi `certificates`/`certs`/`data`/`items`/`results` o array in cima). Le password letterali dentro l'indice NON sono accettate di proposito (sicurezza): solo URL della password. L'API di sideloading.net (citata nel README di quel repo) potrebbe diventare una sorgente futura.
- **M14 (profili non usati)**: i repo contengono anche `.mobileprovision`, ma il pipeline Rust non consuma profili esterni (stesso limite M12: l'identità importata funziona solo col profilo corrispondente). Follow-up possibile, dimmi se lo vuoi.
- **M14 (sicurezza)**: il .p12 scaricato viene messo in cache solo per la durata dell'import e sempre cancellato (finally); la password è scaricata transientemente dall'URL della sorgente e non viene mai loggata né persistita; sha256 verificato se la sorgente lo dichiara; tetto 512 MB e timeout M13 riutilizzati.
- **M14 (test su dispositivo)**: (1) Account → «Certificati enterprise» → + → aggiungi `https://github.com/NexSideloading/certificates` → «Aggiorna» → deve comparire la lista (~20 org); (2) importa uno → snackbar «Certificato importato» e compare nella card «Certificati di firma» sopra; (3) prova a firmare con esso (fallimento sul device atteso per le revocation — errore onesto); (4) aggiungi un URL non http → errore in italiano; (5) rimuovi la sorgente → la lista sparisce.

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

## Batch bug-fix 2026-12-09 (8 segnalazioni utente)

- **Toggle app di sistema (1)**: causa = flag passato invertito al core. Fix `b1575c6`. Da verificare su device.
- **Store + fusione tab (2+3)**: App e Store ora sono un solo tab con TabRow (Libreria | Store); la gestione sorgenti è una subpage separata (icona ingranaggio). Il download mostra progresso determinate (anello + %) quando il server dichiara Content-Length; senza, anello indeterminato. Nessuna fonte predefinita (come da M13/M14). Test manuale su device da fare.
- **Progress pipeline (4)**: anello determinate con % per le fasi che riportano progresso (upload); le fasi senza progresso restano indeterminato onestamente. La barra lineare è stata rimossa.
- **Aggiungi account (5)**: la card account è ora sempre visibile con bottone «Aggiungi un altro account» (dialogo email+password, stesso flusso 2FA del login principale). Il core M12 già supportava il multi-account.
- **Crash occasionale (6)**: il log mostra `DeadSystemException` dal binder dell'accessibility di Android (side system, non codice app) con abort ART su build debuggable (CheckJNI). Mitigazione: BOM Compose 2024.09.00 → 2025.09.01 (la 2026.12.00 richiede compileSdk 37 non disponibile nel canale stabile SDK). Se il crash riappare, va catturato su build release e segnalato come bug di piattaforma; non reproduce in modo deterministico.
- **Lag elenco app (7)**: la lista ora è una LazyColumn con key stabili (prima composeva tutte le app, anche di sistema, in una Column). Verify su device con centinaia di app.
- **Metodo di firma (8)**: nuova card in Installa (account attivo + identità di firma) con bottom sheet: selezione account, certificati locali importati, firma automatica, e certificati enterprise remoti (refresh per sorgente M14 + importa-e-seleziona). Le stringhe d'errore arrivano dal core.
- **Domande per l'utente**: (a) nel fused tab la label del tab resta «App» — ok o preferisci «Libreria»? (b) il progresso download store richiede Content-Length dal server: alcune fonti non lo dichiarano (resterà anello indeterminato) — accettabile?
