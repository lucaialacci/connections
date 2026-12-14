# Connections: server e client in Java

Implementazione client/server del gioco a parole *Connections*: 16 parole da dividere in
4 gruppi da 4 con un tema comune. Progetto del corso **Reti e Laboratorio III (A.A. 2025-2026)**.

- **Server multithread**: un'unica partita globale a tempo, un thread per client (pool
  limitato: se è pieno il client riceve subito `SERVER_FULL`) e notifiche UDP a fine partita.
- **Client da riga di comando** con `SocketChannel` NIO e un thread dedicato alle notifiche.
- **Protocollo JSON**, un messaggio per riga, con codici di errore espliciti.
- **Concorrenza**: `ReentrantReadWriteLock` sulla partita, ordine fisso dei lock e nessun
  I/O dentro le sezioni critiche.
- **Persistenza** su file JSON con scrittura atomica (file temporaneo + rename) e ripresa
  della partita dopo un riavvio.
- **Password** salvate come hash PBKDF2-HMAC-SHA512 con salt casuale (vedi sotto).
- **Test JUnit** sulle regole di gioco e sulla gestione delle password.

## Struttura

```
src/common/     JsonUtils: Gson, file JSON, file di configurazione
src/server/     ServerMain, ClientHandler, GameManager, UserService, PasswordHash,
                PuzzleRepository, Models, RequestException
src/client/     ClientMain, NioClient, UdpListener
test/server/    GameManagerTest, UserServiceTest
config/         server.properties, client.properties
data/           example_puzzles.json (puzzle d'esempio)
manifest/       manifest dei jar eseguibili
```

## Requisiti

Java 8 o successivo. Le librerie esterne non sono nel repository: si scaricano da Maven
Central nella cartella `lib/`.

```bash
mkdir -p lib
curl -L -o lib/gson-2.11.0.jar https://repo1.maven.org/maven2/com/google/code/gson/gson/2.11.0/gson-2.11.0.jar
curl -L -o lib/junit-platform-console-standalone-1.13.4.jar https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/1.13.4/junit-platform-console-standalone-1.13.4.jar
```

Gson serve per compilare ed eseguire; JUnit solo per i test. Su Windows usare `curl.exe`
e `\` nei percorsi.

## Configurazione

I parametri si leggono da due file (non da riga di comando).

`config/server.properties`

| Chiave | Significato |
|---|---|
| `tcp.port`, `udp.port` | porta TCP delle richieste e porta UDP da cui partono le notifiche |
| `game.duration.seconds` | durata di ogni partita |
| `persist.interval.seconds` | ogni quanto salvare utenti e partite su disco |
| `thread.pool.size` | numero massimo di client collegati contemporaneamente |
| `puzzles.file` | file dei puzzle (di default `data/example_puzzles.json`) |
| `users.file`, `state.file` | file in cui il server salva utenti e partite |

`config/client.properties`

| Chiave | Significato |
|---|---|
| `server.host`, `server.tcp.port` | indirizzo del server |
| `client.udp.port` | porta UDP per le notifiche (0 = scelta dal sistema operativo) |
| `response.timeout.ms` | attesa massima di una risposta del server |

## Compilazione ed esecuzione

Tutti i comandi vanno eseguiti dalla cartella del progetto, perché i programmi leggono
`config/` e `data/` con percorsi relativi.

```bash
mkdir -p out
javac -encoding UTF-8 -cp lib/gson-2.11.0.jar -d out src/common/*.java src/server/*.java src/client/*.java
```

Avvio (in due terminali diversi):

```bash
java -cp "out:lib/gson-2.11.0.jar" server.ServerMain
java -cp "out:lib/gson-2.11.0.jar" client.ClientMain
```

Su Windows il separatore del classpath è `;`, ad esempio `java -cp "out;lib\gson-2.11.0.jar" server.ServerMain`.

Il server si arresta con Ctrl+C e salva lo stato. Il client termina con `esci`.

### Jar eseguibili

```bash
jar cfm server.jar manifest/server.mf -C out server -C out common
jar cfm client.jar manifest/client.mf -C out client -C out common
java -jar server.jar
java -jar client.jar
```

Il manifest aggiunge `lib/gson-2.11.0.jar` al classpath, quindi i jar vanno avviati dalla
cartella del progetto.

## Test

```bash
mkdir -p out-test
javac -encoding UTF-8 -cp out:lib/gson-2.11.0.jar:lib/junit-platform-console-standalone-1.13.4.jar -d out-test test/server/*.java
java -jar lib/junit-platform-console-standalone-1.13.4.jar execute --class-path out:out-test:lib/gson-2.11.0.jar --scan-class-path
```

`GameManagerTest` controlla le regole di gioco: punteggio (+6 per gruppo, -4 per errore),
proposte malformate (rifiutate senza penalità), proposte sbagliate ripetute (non contano
due volte), vittoria, sconfitta, statistiche. `UserServiceTest` controlla le password: hash
con salt, login, cambio password e conversione dei vecchi file con password in chiaro.

## Comandi del client

I nomi dei comandi non distinguono maiuscole e minuscole; un argomento che contiene spazi va
scritto tra virgolette.

| Comando | Effetto |
|---|---|
| `register NOME PASSWORD` | registra un nuovo utente |
| `updateCredentials NOME PASSWORD NUOVO_NOME\|- [NUOVA_PASSWORD]` | cambia nome e/o password; `-` lascia il nome invariato |
| `login NOME PASSWORD` | entra nella partita in corso |
| `logout` | esce (niente più proposte né notifiche) |
| `submitProposal P1 P2 P3 P4` | propone un gruppo, es. `submitProposal marte venere giove saturno` |
| `requestGameInfo [ID_PARTITA]` | stato o esito di una partita; senza ID: partita in corso |
| `requestGameStats [ID_PARTITA]` | statistiche di una partita; senza ID: partita in corso |
| `requestLeaderboard [top K \| NOME]` | classifica generale; senza argomenti: completa |
| `requestPlayerStats` | statistiche personali |
| `help` / `esci` | elenco dei comandi / chiusura del client |

Le risposte del server sono stampate come JSON indentato; le notifiche UDP compaiono
precedute da `[Notifica]` non appena arrivano.

## Password

Il server non salva le password: per ogni utente salva un hash PBKDF2-HMAC-SHA512
(`javax.crypto`, nessuna libreria esterna) con un salt casuale di 16 byte e 210.000
iterazioni, il valore consigliato da OWASP. Algoritmo e iterazioni sono salvati con
l'hash, quindi si possono aumentare senza invalidare le password esistenti.

- Il confronto è a tempo costante. Un nome inesistente richiede lo stesso calcolo di uno
  esistente, quindi dai tempi di risposta non si capisce quali nomi sono registrati.
- Il calcolo richiede circa 200 ms e avviene fuori dai lock: un login non blocca gli altri
  giocatori. Dopo il calcolo, sotto il lock, si verifica che nel frattempo la password non
  sia cambiata.
- Un file `users.json` scritto da una versione precedente, con le password in chiaro, viene
  convertito al primo avvio.

Le password viaggiano comunque in chiaro sulla connessione TCP, perché il protocollo del
corso non prevede cifratura: in un uso reale servirebbe TLS.

## File dei puzzle

`data/example_puzzles.json` contiene tre puzzle d'esempio, scritti per questo repository.
Il file dei puzzle fornito dal corso non è incluso. Per usarlo, copiarlo in `data/` e
impostare `puzzles.file` in `config/server.properties`. I puzzle si leggono in streaming,
uno alla volta, quindi il file può essere grande a piacere; finito il file si ricomincia dal primo.
