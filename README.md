# Watch Link

Un'app Flutter (Android) per il **realme Watch S2** che sostituisce Realme Link, pensata per tenere la connessione Bluetooth stabile.

## Come funziona
Realme Link gestisce il Watch S2 tramite l'SDK **IDO / VeryFit** (split `vendorIdoBand`). Il protocollo vero e proprio (formato dei pacchetti, JSON ↔ byte) è implementato nella libreria nativa `libVeryFitMulti.so`. Questa app:

- carica quella libreria, estratta dall'installazione di Realme Link sul tuo telefono, tramite uno shim JNI. `com.veryfit.multi.nativeprotocol.Protocol` deve mantenere esattamente quel package e quei nomi;
- **riscrive da zero tutta la parte BLE e il ciclo di vita**, cioè la parte che nell'originale funziona male.

| UUID | Ruolo |
|---|---|
| `0AF0` | servizio |
| `0AF6` / `0AF7` | comandi: scrittura / notifiche |
| `0AF1` / `0AF2` | dati salute: scrittura / notifiche (pacchetti che iniziano con `0x08`/`0x09`) |

Codici dei comandi usati: `SysEvtSet(9472, 301)` per le info base · `WriteJsonData("{}", 321)` per la batteria · `WriteJsonData(time, 104)` per impostare l'ora · `ProtocolSetNoticeEvt` / `ProtocolSetCallEvt` per notifiche e chiamate.

## Strategia di connessione
- Foreground service (`connectedDevice`, START_STICKY), riavviato al boot e dopo un aggiornamento dell'app
- Un solo oggetto GATT, sempre chiuso con `close()` alla disconnessione (evita gli errori 133)
- Riconnessione con backoff 1→30 s, poi `autoConnect=true` in background (consuma pochissima batteria)
- Reazione allo spegnimento e riaccensione del Bluetooth
- Watchdog: ogni 5 minuti chiede la batteria e, se il collegamento è "morto", si riconnette
- Tutte le chiamate native e GATT passano da un unico thread, con una coda di scrittura serializzata
- Nell'interfaccia, guida per escludere l'app dall'ottimizzazione batteria e per l'accesso alle notifiche

## Uso
```
flutter run
```
**Prima chiudi forzatamente Realme Link o disattivalo.** Se due app pilotano lo stesso orologio, i comandi vanno in conflitto. L'orologio deve essere già associato al telefono.

## Note
- `android/app/src/main/jniLibs/` contiene codice proprietario Realme/IDO: è escluso da git, non pubblicarlo.
- Ancora da fare: decodificare i JSON della sincronizzazione salute (passi, battito, sonno), oggi visibili solo nel log; meteo; musica; quadranti.
