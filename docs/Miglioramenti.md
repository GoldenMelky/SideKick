# Miglioramenti
- [UI] In avanzamento pipeline gli stage iniziati con lo spinner blu non vengono mai finiti, per esempio "App ID" resta con lo spinner mentre "Provisioning" è già iniziato. l'unico stage che viene "terminato" visualmente è "Installazione". inoltre quelli di cui si sa la percentuale come signing, upload e installation, sarebbe bello se si vedese il progresso: al posto dello spinner un "progresso". intoltre lo stage "Certificato" resta inattivo, "in attesa", non viene proprio chiamato.
- Nella libreria ipa, la voce "installata" dovrebbe verificare che l'app sia effettivamente installata sul dispostivo connesso, magari tiene un database locale che viene aggiornato ogni volta che viene connesso il dispsotivo, magari un database diviso per dispostivi (metti caso ho più dispsitivi). 
- il counter degli app id dovrebbe aggiornarsi quando teroicamente c'è una modifica (per esempio quando si installa una nuova app), magari si installa un app ma con un app id già firmato quindi non scala. 
- [feature] poter importare dei certificati custom e firmare con quelli, con possibilità di avere una "libreria" di certificati e molteplici apple id con cui fare l'accesso, e al momento dell'installazione chiede come firmarlo (come "app ipa selezionata" e "dispostivo di destinazione", una cosa simile per la firma, dove viene mostrato tipo "account 1", "account 2", e con una tab puoi switchare se vedere gli account o i certificati importati manualmente).
- [feature] scraper di certificati, supporto ad altri formati
- [feature] app store, con aggiunta di repo e supporto ad altri formati
- [feature] controllo completo dell'ipad, come con itunes o pymobiledevice3, come gestire le app ecc.... (mi interessa disinstallare app in bulk e gestione dello spazio di archiviazione)
- [feature] JIT, non ne so nulla, è da capire bene
- aggiungere più lingue
- togliere tutte le simulazioni

