# TODO: collaudi da fare

Verifiche che i test automatici non possono coprire: servono un ricevitore reale, segnali in aria o una persona davanti all'app. Quando una voce è fatta, spunta la casella e annota data ed esito; quando tutte le voci di una sezione sono chiuse, riporta l'esito in [DEVELOPMENT.md](../DEVELOPMENT.md) e togli la sezione.

## Modi digitali (1.4.0)

Criteri di dettaglio: [DEVELOPMENT.md, "Collaudo funzionale della 1.4.0"](../DEVELOPMENT.md#collaudo-funzionale-della-140-modi-digitali). Architettura e protocollo: [ARCHITECTURE.md §3.6 e §4.6.1](../ARCHITECTURE.md#461-modi-digitali-algoritmi-comportamento-e-decisioni).

### Collaudo funzionale

- [ ] Punti 1–24 del collaudo 1.4.0 in `DEVELOPMENT.md` (nessun esito registrato finora; i punti 18–24 coprono le funzioni completate il 30/11/2026).

### Verifiche dal vivo rimaste aperte dopo lo sviluppo

- [ ] **HFDL:** nessun messaggio ricevuto nelle prove di novembre 2026 (8942 e 11384 kHz, 2 minuti ciascuna). Parser e test usano messaggi sintetici ricavati dal formato documentato di dumphfdl: verificare con traffico reale il raggruppamento (Uplink/Downlink, volo, posizione) e la posizione del ricevitore da `lowres_latlon`, salvare una traccia con `ExtProbe` e aggiungerla come fixture in `ServerDecoderExtrasTests`.
- [ ] **ALE 2G:** testo esatto di `active=` e degli eventi su un canale ALE reale; salvare una traccia come fixture di test.
- [ ] **DSC:** confermare la polarità (simbolo 1 = tono basso) con una ricezione reale su 2187,5 o 8414,5 kHz; finora verificata solo con segnali sintetici.
- [ ] **SSTV:** nessuna trasmissione ricevuta durante le prove; verificare immagine, nome del modo, ID FSK e "Reset" durante una ricezione su 14230 kHz.
- [ ] **FAX "Allinea":** direzione e precisione dell'allineamento dopo il clic, su una carta DWD reale.
- [ ] **Zoom delle immagini:** disposizione dei comandi su una finestra stretta.
- [ ] **Scope mark/space:** leggibilità su RTTY DWD, NAVTEX 518 kHz e DSC reali e carico delle 8 ricomposizioni al secondo.
- [ ] **Raster AM dell'AFC:** aggancio su stazioni reali in onde medie (9 kHz in Europa, 10 kHz nelle Americhe) e corte (5 kHz).
- [ ] **RTTY DWD e impostazioni salvate:** chi aveva già scelto il preset DWD tiene la tabella US-TTY nel `settings.json` (il campo nuovo prende il default): verificare che riselezionando il preset passi a "ITA2 internazionale".
- [ ] **Limite `ext_api_nchans`:** provare un ricevitore con limite basso (0, 1–2) e uno con il valore predefinito `-1` (possibile anomalia del server: rifiuterebbe tutto). Oggi il rifiuto è coperto solo da test con trasporto finto.
- [ ] **Avvio di un decoder e scansione:** avviare un decoder ferma la scansione e avviare una scansione ferma il decoder (logica nel controller, senza test automatici).
- [ ] **Squelch RF dei decoder:** su RTTY/NAVTEX con soglia sopra il rumore, nessun testo tra le trasmissioni; alla riapertura il decoder riaggancia.

### Riconoscimento automatico del modo

I test usano segnali sintetici (pause a energia zero, toni puliti): le soglie vanno tarate sull'aria.

- [ ] Misura su un corpus reale annotato (registrazioni WAV fatte con l'app, con frequenza e modo): obiettivo indicativo ≥ 90 % di riconoscimenti corretti su FSK, NAVTEX, CW e FAX e < 5 % di falsi positivi su rumore e voce.
- [ ] Sincronismo FT8/FT4/WSPR: soglie del rapporto (oggi ≥ 1,6 allineato, ≤ 1,15 escluso) e ritardi reali dei frame (ricerca da −1 a +2,5 s) su segnali deboli e bande affollate; falsi positivi e negativi senza frequenza nota.
- [ ] Velocità FSK: coerenza ed errore della stima su RTTY HF reale con fading e multipath, anche a 75 baud.
- [ ] Decoder in prova: tassi di conferma e scarto su RTTY, NAVTEX e DSC deboli; verificare che la penalità di −0,35 non scarti segnali veri marginali.
- [ ] Intestazione VIS SSTV con QSB e offset di sintonia di ±30–50 Hz.
- [ ] Shift NAVTEX/DSC reale contro stimato (correzione 200 → 170 Hz basata sul modello sintetico).
- [ ] Esclusione della voce SSB: il VAD attuale (`HfSpectralVad`) scambia i toni stazionari per voce e non è usato dal riconoscimento; valutare un VAD diverso o ritarato.
