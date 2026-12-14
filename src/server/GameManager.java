package server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
import common.JsonUtils;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import server.Models.ErrorCode;
import server.Models.GameState;
import server.Models.PlayerState;
import server.Models.PlayerStatus;
import server.Models.WordGroup;

/**
 * La partita globale: un solo puzzle attivo per tutti i giocatori, per
 * game.duration.seconds secondi. Gestisce proposte, fine partita, storico,
 * notifiche UDP e salvataggio su disco.
 *
 * Sincronizzazione: partita corrente, storico e contatore delle partite sono protetti
 * da un ReentrantReadWriteLock. Le letture (info, statistiche, salvataggio) possono
 * procedere in parallelo; le modifiche (login, proposte, fine partita) sono esclusive.
 * Un thread "timer" chiude le partite allo scadere e salva lo stato periodicamente.
 */
final class GameManager {
    /** Valore di gameId che nel protocollo indica la partita in corso. */
    static final int CURRENT_GAME = -1;

    /** Formato del file server_state.json. */
    private static class StateFile {
        @SerializedName(value = "nextGameId", alternate = "nextPuzzleIndex")
        int nextGameId;
        GameState currentGame;
        Map<Integer, GameState> gameHistory = new HashMap<>();
    }

    private final PuzzleRepository puzzles;
    private final UserService users;
    private final long durationMillis;
    private final Path stateFile;
    private final Path usersFile;
    private final DatagramSocket udp;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "game-timer");
        t.setDaemon(true);
        return t;
    });

    // stato protetto da lock
    private int nextGameId;
    private GameState current;
    private Map<Integer, GameState> history = new HashMap<>();

    GameManager(PuzzleRepository puzzles, UserService users, int durationSeconds, int udpPort,
                Path stateFile, Path usersFile) throws SocketException {
        this.puzzles = puzzles;
        this.users = users;
        this.durationMillis = durationSeconds * 1000L;
        this.stateFile = stateFile;
        this.usersFile = usersFile;
        this.udp = new DatagramSocket(udpPort);
    }

    /** Ripristina lo stato salvato, riprende (o avvia) la partita e attiva il salvataggio periodico. */
    void start(int saveIntervalSeconds) throws IOException {
        if (Files.exists(usersFile)) {
            users.load(JsonUtils.readFile(usersFile));
        }
        if (Files.exists(stateFile)) {
            StateFile saved = JsonUtils.GSON.fromJson(JsonUtils.readFile(stateFile), StateFile.class);
            if (saved != null) {
                nextGameId = saved.nextGameId;
                current = saved.currentGame;
                if (saved.gameHistory != null) {
                    history = saved.gameHistory;
                }
            }
        }
        puzzles.skip(nextGameId);

        if (current != null && current.active) {
            long left = current.startTimeMillis + durationMillis - System.currentTimeMillis();
            if (left > 0) {
                scheduleEnd(current.gameId, left);
            } else {
                endGame(current.gameId);   // scaduta mentre il server era spento
            }
        } else {
            lock.writeLock().lock();
            try {
                startNewGame(Collections.<String>emptySet());
            } finally {
                lock.writeLock().unlock();
            }
        }
        timer.scheduleAtFixedRate(this::save, saveIntervalSeconds, saveIntervalSeconds, TimeUnit.SECONDS);
    }

    /** Chiamato all'arresto del server: ferma il timer e fa l'ultimo salvataggio. */
    void shutdown() {
        timer.shutdownNow();
        save();
        udp.close();
    }

    /**
     * Salva partite e utenti. La fotografia dei dati si prende sotto il lock
     * (così partite e statistiche sono coerenti tra loro); la scrittura su disco
     * avviene dopo, senza bloccare i giocatori. synchronized evita due salvataggi insieme.
     */
    synchronized void save() {
        String state;
        String usersJson;
        lock.readLock().lock();
        try {
            StateFile file = new StateFile();
            file.nextGameId = nextGameId;
            file.currentGame = current;
            file.gameHistory = history;
            state = JsonUtils.GSON.toJson(file);
            usersJson = users.toJson();
        } finally {
            lock.readLock().unlock();
        }
        try {
            JsonUtils.writeFile(stateFile, state);
            JsonUtils.writeFile(usersFile, usersJson);
        } catch (IOException e) {
            System.err.println("Salvataggio non riuscito: " + e.getMessage());
        }
    }

    /** Al login il giocatore entra nella partita in corso (o ritrova il suo stato) e ne riceve le informazioni. */
    JsonObject join(String user) {
        lock.writeLock().lock();
        try {
            if (!current.players.containsKey(user)) {
                current.players.put(user, new PlayerState());
            }
            return info(user, current);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Valuta una proposta di 4 parole (maiuscole/minuscole indifferenti).
     * Una proposta malformata o già fatta è un errore che non cambia lo stato.
     */
    JsonObject submitProposal(String user, List<String> proposal) {
        lock.writeLock().lock();
        try {
            PlayerState player = current.players.get(user);
            if (player == null) {
                player = new PlayerState();
                current.players.put(user, player);
            }
            if (player.status(current.active) != PlayerStatus.PLAYING) {
                throw new RequestException(ErrorCode.PLAYER_GAME_OVER);
            }
            Set<String> words = new HashSet<>();
            for (String word : proposal) {
                words.add(word.trim().toUpperCase(Locale.ROOT));
            }
            if (proposal.size() != 4 || words.size() != 4 || !remainingWords(current, player).containsAll(words)) {
                throw new RequestException(ErrorCode.INVALID_PROPOSAL);
            }

            JsonObject resp = new JsonObject();
            WordGroup group = findGroup(current, words);
            if (group != null) {
                player.solvedGroups.add(group);
                resp.addProperty("result", "correct");
                resp.addProperty("theme", group.theme);
            } else {
                if (!player.wrongProposals.add(proposalKey(words))) {
                    throw new RequestException(ErrorCode.ALREADY_PROPOSED);
                }
                resp.addProperty("result", "wrong");
            }
            merge(resp, info(user, current));

            PlayerStatus status = player.status(true);
            if (status != PlayerStatus.PLAYING) {
                // partita conclusa per questo giocatore: statistiche aggiornate e, nella risposta,
                // soluzione (già in info) e statistiche della partita
                users.recordResult(user, player, status);
                merge(resp, stats(current));
            }
            return resp;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** requestGameInfo: stato della partita in corso o esito di una partita conclusa. */
    JsonObject gameInfo(String user, int gameId) {
        lock.readLock().lock();
        try {
            return info(user, find(gameId));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** requestGameStats: statistiche di una partita. */
    JsonObject gameStats(int gameId) {
        lock.readLock().lock();
        try {
            return stats(find(gameId));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Cambio credenziali. Verifica della vecchia password e hash della nuova sono lenti,
     * quindi si fanno prima di prendere il lock. Il cambio vero e proprio avviene sotto il
     * lock della partita: se cambia il nome, il giocatore va rinominato anche nelle partite,
     * altrimenti col nome nuovo potrebbe rigiocare da capo la partita in corso.
     */
    void updateCredentials(String oldName, String oldPsw, String newName, String newPsw) {
        UserService.CredentialsChange change = users.prepareUpdate(oldName, oldPsw, newName, newPsw);
        lock.writeLock().lock();
        try {
            if (users.apply(change)) {
                rename(current, oldName, newName);
                for (GameState game : history.values()) {
                    rename(game, oldName, newName);
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ------------------------------------------------------------------ fine partita (thread timer)

    private void scheduleEnd(int gameId, long delayMillis) {
        timer.schedule(() -> endGame(gameId), delayMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Tempo scaduto: chiude la partita, aggiorna le statistiche di chi non aveva finito,
     * manda a ogni partecipante collegato l'esito e le statistiche (GAME_ENDED),
     * avvia la partita successiva e manda le nuove parole ai collegati (NEW_GAME_STARTED).
     * I pacchetti UDP si preparano sotto il lock e si inviano dopo averlo rilasciato.
     */
    private void endGame(int gameId) {
        List<DatagramPacket> packets = new ArrayList<>();
        lock.writeLock().lock();
        try {
            if (current == null || current.gameId != gameId || !current.active) {
                return;
            }
            GameState ended = current;
            ended.active = false;
            history.put(ended.gameId, ended);
            for (Map.Entry<String, PlayerState> e : ended.players.entrySet()) {
                if (e.getValue().status(false) == PlayerStatus.TIMEOUT) {
                    users.recordResult(e.getKey(), e.getValue(), PlayerStatus.TIMEOUT);
                }
            }

            Map<String, InetSocketAddress> online = users.onlineUsers();
            JsonObject endStats = stats(ended);
            for (String name : ended.players.keySet()) {
                addPacket(packets, online.get(name), "GAME_ENDED", info(name, ended), endStats);
            }
            startNewGame(online.keySet());   // chi è collegato partecipa in automatico
            for (Map.Entry<String, InetSocketAddress> e : online.entrySet()) {
                addPacket(packets, e.getValue(), "NEW_GAME_STARTED", info(e.getKey(), current), null);
            }
        } catch (IOException e) {
            System.err.println("Impossibile avviare una nuova partita: " + e.getMessage());
        } finally {
            lock.writeLock().unlock();
        }
        for (DatagramPacket packet : packets) {
            try {
                udp.send(packet);
            } catch (IOException e) {
                System.err.println("Notifica UDP non inviata a " + packet.getSocketAddress() + ": " + e.getMessage());
            }
        }
        save();
    }

    /** Crea la nuova partita globale con il puzzle successivo (chiamato col lock di scrittura). */
    private void startNewGame(Collection<String> players) throws IOException {
        GameState game = new GameState();
        game.gameId = nextGameId;
        game.definition = puzzles.next();
        for (WordGroup group : game.definition.groups) {
            game.shuffledWords.addAll(group.words);
        }
        Collections.shuffle(game.shuffledWords);
        game.startTimeMillis = System.currentTimeMillis();
        game.active = true;
        for (String name : players) {
            game.players.put(name, new PlayerState());
        }
        current = game;
        nextGameId++;
        scheduleEnd(game.gameId, durationMillis);
    }

    // ------------------------------------------------------------------ costruzione delle risposte (col lock già preso)

    /**
     * Informazioni su una partita per un giocatore. Se la partita è ancora in corso per lui:
     * tempo rimasto, parole ancora da raggruppare, gruppi trovati, errori, punteggio.
     * Se è conclusa (tempo scaduto, oppure lui ha vinto/perso): la soluzione completa
     * e il suo risultato.
     */
    private JsonObject info(String user, GameState game) {
        JsonObject o = new JsonObject();
        o.addProperty("gameId", game.gameId);
        o.addProperty("active", game.active);
        if (game.active) {
            o.addProperty("timeRemainingSec", secondsLeft(game));
        }
        PlayerState player = game.players.get(user);
        boolean concluded = !game.active || (player != null && player.status(true) != PlayerStatus.PLAYING);
        if (concluded) {
            o.add("groups", JsonUtils.GSON.toJsonTree(game.definition.groups));
        } else {
            o.add("remainingWords", JsonUtils.GSON.toJsonTree(remainingWords(game, player)));
        }
        if (player != null) {
            o.addProperty("playerStatus", player.status(game.active).name());
            o.add("solvedGroups", JsonUtils.GSON.toJsonTree(player.solvedGroups));
            o.addProperty("correctGroups", player.correct());
            o.addProperty("mistakes", player.mistakes());
            o.addProperty("score", player.score());
        }
        return o;
    }

    /** Statistiche di una partita; se conclusa anche punteggio medio e classifica della partita. */
    private JsonObject stats(GameState game) {
        int playing = 0;
        int won = 0;
        int lost = 0;
        int totalScore = 0;
        for (PlayerState p : game.players.values()) {
            PlayerStatus status = p.status(game.active);
            if (status == PlayerStatus.PLAYING) {
                playing++;
            } else if (status == PlayerStatus.WON) {
                won++;
            } else if (status == PlayerStatus.LOST) {
                lost++;
            }
            totalScore += p.score();
        }
        JsonObject o = new JsonObject();
        o.addProperty("gameId", game.gameId);
        o.addProperty("active", game.active);
        if (game.active) {
            o.addProperty("timeRemainingSec", secondsLeft(game));
            o.addProperty("playersPlaying", playing);
        } else {
            o.addProperty("playersParticipated", game.players.size());
        }
        o.addProperty("playersFinished", won + lost);
        o.addProperty("playersWon", won);
        if (!game.active) {
            int n = game.players.size();
            o.addProperty("averageScore", n == 0 ? 0.0 : Math.round(100.0 * totalScore / n) / 100.0);
            o.add("ranking", ranking(game));
        }
        return o;
    }

    /** Classifica della partita: giocatori ordinati per punteggio. */
    private static JsonArray ranking(GameState game) {
        List<String> names = new ArrayList<>(game.players.keySet());
        names.sort(Comparator.comparingInt((String n) -> game.players.get(n).score()).reversed()
                .thenComparing(n -> n));
        JsonArray rows = new JsonArray();
        for (String name : names) {
            PlayerState p = game.players.get(name);
            JsonObject row = new JsonObject();
            row.addProperty("name", name);
            row.addProperty("score", p.score());
            row.addProperty("playerStatus", p.status(game.active).name());
            rows.add(row);
        }
        return rows;
    }

    // ------------------------------------------------------------------ funzioni di supporto

    private GameState find(int gameId) {
        if (gameId == CURRENT_GAME || gameId == current.gameId) {
            return current;
        }
        GameState game = history.get(gameId);
        if (game == null) {
            throw new RequestException(ErrorCode.GAME_NOT_FOUND);
        }
        return game;
    }

    private long secondsLeft(GameState game) {
        return Math.max(0, (game.startTimeMillis + durationMillis - System.currentTimeMillis()) / 1000);
    }

    /** Le parole non ancora raggruppate dal giocatore, nell'ordine mescolato della partita. */
    private static List<String> remainingWords(GameState game, PlayerState player) {
        List<String> words = new ArrayList<>(game.shuffledWords);
        if (player != null) {
            for (WordGroup group : player.solvedGroups) {
                words.removeAll(group.words);
            }
        }
        return words;
    }

    private static WordGroup findGroup(GameState game, Set<String> words) {
        for (WordGroup group : game.definition.groups) {
            if (words.equals(new HashSet<>(group.words))) {
                return group;
            }
        }
        return null;
    }

    /** Chiave indipendente dall'ordine: {B,A,D,C} e {A,B,C,D} danno "A|B|C|D". */
    private static String proposalKey(Set<String> words) {
        List<String> sorted = new ArrayList<>(words);
        Collections.sort(sorted);
        return String.join("|", sorted);
    }

    private static void rename(GameState game, String from, String to) {
        PlayerState player = game.players.remove(from);
        if (player != null) {
            game.players.put(to, player);
        }
    }

    private static void merge(JsonObject target, JsonObject source) {
        for (Map.Entry<String, JsonElement> e : source.entrySet()) {
            target.add(e.getKey(), e.getValue());
        }
    }

    /** Prepara una notifica UDP (se l'utente ha un indirizzo UDP registrato). */
    private static void addPacket(List<DatagramPacket> packets, InetSocketAddress to, String type,
                                  JsonObject body, JsonObject extra) {
        if (to == null) {
            return;
        }
        JsonObject msg = new JsonObject();
        msg.addProperty("notificationType", type);
        merge(msg, body);
        if (extra != null) {
            merge(msg, extra);
        }
        byte[] data = msg.toString().getBytes(StandardCharsets.UTF_8);
        packets.add(new DatagramPacket(data, data.length, to.getAddress(), to.getPort()));
    }
}
