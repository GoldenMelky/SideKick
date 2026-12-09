# Miglioramenti — bozza argomentata (in attesa di conferma)

Legenda effort: S = mezza giornata, M = 1–2 sessioni, L = 3+ sessioni, XL = milestone dedicata.
Stato: BOZZA — nessun codice toccato; ogni voce va confermata/modificata dall'utente prima di diventare sotto-task.

## 1. [UI] Pipeline di installazione: stage che non si completano + avanzamento reale

**Problema.** Durante l'installazione gli stage avviati restano con lo spinner
("App ID" non si chiude mai, "Certificato" resta "in attesa" e non parte
affatto); l'unico stage che si chiude visivamente è "Installazione". Inoltre
i step con percentuale nota (firma, upload, installazione) mostrano solo uno
spinner invece del progresso.

**Cause probabili (da confermare con un test).**
- Il core emette `InstallStep` per *cambio di fase* (la frazione di progresso
  0.10/0.15/0.20 corrisponde a CERTIFICATE/APP_ID/PROVISIONING), ma non emette
  un evento DONE esplicito per ogni stage: la UI chiude uno stage solo quando
  ne arriva uno successivo, quindi l'ultimo resta sospeso.
- "Certificato" non viene chiamato perché quando il certificato è già in cache
  (vault) il percorso Rust lo salta senza emettere STARTED.
- Le percentuali dei callback (0–100%) esistono lato Rust ma la UI non le usa.

**Proposta.**
- Core: emettere STARTED **e** DONE per ogni stage, incluso Certificato-cache
  (STARTED→DONE immediato).
- UI: chiusura garantita di ogni stage; `LinearProgressIndicator` con
  percentuale per Signing/Upload/Installation al posto dello spinner.

**Rischi/Dipendenze.** Nessuna modifica al contratto `SideloadCore` (gli
eventi esistono già). **Effort: M. Priorità: alta** (è il flusso principale).

## 2. [Feature] Stato "Installata" reale, per dispositivo

**Problema.** "Installata" è solo stato client-side: l'iPad potrebbe non averla
(o averla rimossa) e la libreria non lo sa.

**Proposta.**
- A ogni connessione dispositivo (USB o Wi-Fi) il core interroga l'elenco delle
  app installate (`InstallationProxy` del crate idevice, già nella.dependenza)
  e confronta i bundle ID con la libreria.
- Mappa per-dispositivo (UDID → set di bundle ID) persistita in un JSON
  app-private, aggiornata a ogni connessione, dopo ogni installazione e dopo
  ogni disinstallazione rilevata.
- La UI mostra "Installata su N dispositivi" con dettaglio per dispositivo.

**Rischi/Dipendenze.** Serve un **nuovo metodo nel contratto `SideloadCore`**
(es. `deviceInstalledApps(deviceId): Result<Set<String>>`): la regola "non
cambiare il contratto" va quindi relaxata con tua conferma esplicita. Lookup
delle app di sistema lenta (filtriamo solo le bundle ID della libreria).
**Effort: L. Priorità: media.**

## 3. [Fix] Counter app-id settimanale affidabile

**Problema.** Il contatore (limite 10 app-id/settimana) è in memoria e
best-effort: si resetta a ogni riavvio e non riflette se l'app-id è davvero
nuovo sul portale (stesso bundle ID già firmato → non consuma quota, oggi non
lo distinguiamo).

**Proposta.**
- Il Rust sa se la registrazione dell'app-id sul portale ha creato un id nuovo
  o ha riusato uno esistente: propagate questo esito all'evento di installazione.
- Persistere il contatore (prefs) con reset settimanale (prima installazione
  dopo 7 giorni → reset).
- UI: contatore reale invece del 10 fisso.

**Rischi/Dipendenze.** Semantica di `max_quantity` non verificata upstream
(già noted in STATUS); il contatore resta un' stima lato client. **Effort: S.
Priorità: media-bassa.**

## 4. [Feature] Multi-account Apple + libreria certificati custom

**Problema/Bisogno.** Un solo Apple ID oggi; si vorrebbe: libreria di
certificati importati + più account, e alla firma scegliere chi firma
(account 1, account 2, certificato importato…) in base a app e dispositivo.

**Proposta (a fasi).**
1. Storage: il vault Keystore è già keyed → aggiungere namespace per account
   (sessione, anisette, certificato per account).
2. UI account: switch account nella schermata Account (login/logout per
   account, uno attivo di default).
3. Import certificati: accettazione `.p12`/`.pfx` (cert+chiave) e catene;
   validazione (scadenza, corrispondenza cert/chiave) e libreria.
4. Scelta alla firma: dialog con tab "Account" / "Certificati importati",
   pre-selezione per app+dispositivo, memorizzazione della scelta.

**Rischi/Dipendenze.** La vendor `Sideloader` assume il team cert preso dal
vault: firmare con materiale esterno richiede patch del vendor (come già fatto
per `set_extra_entitlements`). Gli account free hanno limiti portal diversi;
l'anisette è per-account. **Effort: XL (4 sotto-milestone). Priorità: alta se
ti servono più Apple ID, altrimenti rinviare.**

## 5. [Feature] Scraper certificati + altri formati

**Problema/Bisogno.** Oggi i certificati arrivano solo dal flusso Apple;
servirebbero import da altri formati/fonti.

**Proposta.** Fondersi con la fase 3 del punto 4: parser `.p12`/`.pfx`,
`.cer`+chiave separata, eventuale "scraper" = import da URL/file di catene
PEM. Validazione comune (X.509, chiave abbinata, scadenza).

**Rischi/Dipendenze.** Dipende dal punto 4 (storage + firma esterna).
**Effort: M (dentro il 4). Priorità: ereditata dal 4.**

## 6. [Feature] "App Store" con repo e altri formati

**Problema/Bisogno.** Import IPA manuale uno alla volta; si vorrebbe un
catalogo (repo) con download e formati aggiuntivi.

**Proposta.**
- Indice repo in JSON ospitato静态 (es. `index.json`: nome, bundle ID,
  versione, URL IPA, sha256): aggiungi repo → sfoglia → importa.
- Pipeline di import: download con resume, verifica sha256, parsing IPA
  (gia esiste), addition alla libreria con provenienza tracciata.
- "Altri formati": `.ipa` già ok; valutare `.tipa` (zip nuda) e archive con
  payload/.app gia estratto.

**Rischi/Dipendenze.** Modello di fiducia (quali repo?): solo URL che
configuri tu, niente contenuto eseguito. Aspetto legale a tuo carico nella
scelta dei repo. **Effort: L. Priorità: media.**

## 7. [Feature] Gestione completa iPad (stile iTunes/pymobiledevice3)

**Problema/Bisogno.** GESTIRE le app sul dispositivo: disinstallazione in
bulk, spazio di archiviazione per app, più in generale operazioni device.

**Proposta (a tagli).**
1. Elenco app installate sul dispositivo (serve il lookup del punto 2).
2. Disinstallazione multipla (selezione multipla + conferma) via
   `InstallationProxy.uninstall`.
3. Spazio: dimensione dati per app via `house_arrest` (GetDataSize) e totali.
4. (extra, se richiesto) screenshot, backup light — fuori scope iniziale.

**Rischi/Dipendenze.** Nuovi metodi nel contratto `SideloadCore` (come il
punto 2): conferma esplicita richiesta. `house_arrest` va testato su device.
**Effort: L. Priorità: alta** (valore quotidiano alto).

## 8. [Ricerca] JIT

**Problema.** "JIT" qui significa probabilmente: far girare app che vogliono
la compilazione JIT (es. emulatori tipo UTM, browser con JIT aggressivo) su
iOS senza Jailbreak. Su iOS senzajb la JIT non è concessa da Apple; ciò che
si può fare via sideload è limited (entitlement `get-task-allow` +
`dynamic-codesigning` aiutano solo con debug, e UTM senzajb usa un percorso
 Diverso).

**Proposta.** Spike di ricerca (nessun codice): documentare cosa NOcisione
realmente UTM/others senzajb, quali entitlement richiede, se il nostro
flusso di firma (`set_extra_entitlements`) può bastare. Decisione solo dopo.

**Effort: S (ricerca) + da rideterminare. Priorità: da decidere dopo lo
spike.**

## 9. [i18n] Più lingue

**Problema.** Tutte le stringhe (UI + errori mappati in italiano) sono
hardcodeate in italiano nei sorgenti.

**Proposta.** Estrazione in `strings.xml` (IT default) + `values-en/`; il
mapper `italianMessage` diventa un mapper per-locale (IT/EN). Meccanico ma
voluminoso: farlo prima delle grandi feature nuove (4/6/7) evita doppi
lavori.

**Rischi/Dipendenze.** Nessuna. **Effort: M. Priorità: media (meglio prima
del 4/6/7).**

## 10. [Cleanup] Togliere "le simulazioni"

**Ambiguo — da confermare.** Interpretazioni possibili:
- (a) Togliere `FakeSideloadCore` e il flag `-PuseFake` (resta solo il core
      reale; i test unitari userebbero mock dedicati o spariscono).
- (b) Togliere solo i comportamenti "simulati" visibili (es. contatore quota
      10 fisso, stati finti) mantenendo il Fake per i test.
- (c)altro (dimmi tu).

**Proposta.** Conferma richiesta prima di toccare qualcosa: il Fake serve oggi
ai test e allo sviluppo UI-only; rimuoverlo ha un costo sui test.
**Effort: S–M a seconda dell'interpretazione.**

## Ordine suggerito (da confermare)

1. **Punto 1** (UI pipeline) — quick win, flusso principale.
2. **Punto 7 tagli 1–2** (lookup + uninstall bulk) — alto valore quotidiano.
3. **Punto 3** (counter) — piccolo, insieme al 7.
4. **Punto 9** (i18n) — prima delle feature grandi.
5. **Punto 2** (installata reale) — infra del 7.
6. **Punti 4+5** (multi-account + certificati) — milestone dedicata.
7. **Punto 6** (repo/store) — dopo il 4.
8. **Punto 8** (JIT spike) e **10** (simulazioni) — quando deciderai.

## Domande aperte per te

1. Punto 10: quale interpretazione (a/b/c)?
2. Punti 2 e 7: mi autorizzi ad **aggiungere** metodi al contratto
   `SideloadCore` (non modificarne gli esistenti)?
3. Punto 4: ti servono davvero più Apple ID adesso, o lo rinviiamo?
4. Ordine suggerito: ok così o preferisci un ordine diverso?

---

## ESITO CONFERMA (2026-12-09)

- 10: interpretazione (a)+(b) — via FakeSideloadCore + `-PuseFake` + comportamenti simulati visibili.
- 2/7: autorizzata l'aggiunta di metodi al contratto `SideloadCore`.
- 4: da fare subito (non rinviato).
- Ordine confermato: 1 → 7 → 3 → 9 → 2 → 4+5 → 6 → 8 → 10.
- 5: solo la parte "scraper" va per ultima; obiettivo = certificati enterprise recenti (esign/ksign/p12) integrati in app; da cercare una fonte affidabile dopo gli altri punti.
- 6: supportare repo stile AltStore / esign / Scarlet.
- 7: studiare i successori di iTunes (iMazing, 3uTools, Apple Configurator…) e valutare le funzioni da aggiungere.
- 8: ridefinito — esportazione del certificato per il JIT-less (es. LiveContainer), non ricerca JIT.
- Pianificazione: milestone M7–M16 in `docs/STATUS.md`.
