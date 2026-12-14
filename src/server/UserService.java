package server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import common.JsonUtils;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import server.Models.ErrorCode;
import server.Models.PlayerState;
import server.Models.PlayerStats;
import server.Models.PlayerStatus;
import server.Models.User;

/**
 * Utenti registrati, utenti collegati (con l'indirizzo UDP per le notifiche),
 * statistiche personali e classifica generale.
 *
 * Sincronizzazione: le due mappe si usano solo in metodi o blocchi synchronized, quindi
 * da un thread alla volta. Il calcolo degli hash delle password (PBKDF2, lento di
 * proposito) avviene invece fuori dal lock, altrimenti ogni login bloccherebbe tutti gli
 * altri utenti per la sua durata; dopo il calcolo, sotto il lock, si controlla che nel
 * frattempo la password non sia cambiata.
 * GameManager chiama questi metodi mentre tiene il proprio lock, mai il contrario:
 * l'ordine di acquisizione è sempre "lock partita -> lock utenti", quindi non si possono
 * creare deadlock.
 */
final class UserService {

    /** Formato del file users.json. */
    private static class UsersFile {
        Map<String, User> users = new HashMap<>();
    }

    private Map<String, User> users = new HashMap<>();
    // utenti collegati -> indirizzo UDP per le notifiche (null se il client non l'ha indicato)
    private final Map<String, InetSocketAddress> online = new HashMap<>();

    /**
     * Carica users.json. I file della versione precedente avevano la password in chiaro
     * (campo "password"): viene convertita in hash e al primo salvataggio sparisce dal file.
     */
    synchronized void load(String json) {
        JsonElement root = JsonParser.parseString(json);
        if (root.isJsonObject() && root.getAsJsonObject().has("users")) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject().getAsJsonObject("users").entrySet()) {
                JsonObject user = e.getValue().getAsJsonObject();
                JsonElement plain = user.remove("password");
                if (plain != null && !user.has("passwordHash")) {
                    user.add("passwordHash", JsonUtils.GSON.toJsonTree(PasswordHash.create(plain.getAsString())));
                }
            }
        }
        UsersFile file = JsonUtils.GSON.fromJson(root, UsersFile.class);
        if (file != null && file.users != null) {
            users = file.users;
        }
    }

    synchronized String toJson() {
        UsersFile file = new UsersFile();
        file.users = users;
        return JsonUtils.GSON.toJson(file);
    }

    /** Registra un nuovo utente. L'hash si calcola prima di prendere il lock. */
    void register(String name, String psw) {
        if (!valid(name) || !valid(psw)) {
            throw new RequestException(ErrorCode.INVALID_USER_DATA);
        }
        PasswordHash hash = PasswordHash.create(psw);
        synchronized (this) {
            if (users.containsKey(name)) {
                throw new RequestException(ErrorCode.NAME_TAKEN);
            }
            users.put(name, new User(name, hash));
        }
    }

    /** Un utente può essere collegato da un solo client alla volta. */
    void login(String name, String psw, InetSocketAddress udpAddress) {
        PasswordHash checked = authenticate(name, psw);
        synchronized (this) {
            requireUnchanged(name, checked);
            if (online.containsKey(name)) {
                throw new RequestException(ErrorCode.ALREADY_LOGGED_IN);
            }
            online.put(name, udpAddress);
        }
    }

    synchronized void logout(String name) {
        online.remove(name);
    }

    /** Un cambio di nome e/o password con la vecchia password già verificata e il nuovo hash già calcolato. */
    static final class CredentialsChange {
        private final String oldName;
        private final PasswordHash checked;   // l'hash con cui è stata verificata la vecchia password
        private final String newName;          // null = nome invariato
        private final PasswordHash newHash;    // null = password invariata

        private CredentialsChange(String oldName, PasswordHash checked, String newName, PasswordHash newHash) {
            this.oldName = oldName;
            this.checked = checked;
            this.newName = newName;
            this.newHash = newHash;
        }
    }

    /**
     * Prima metà di updateCredentials, senza lock: verifica la vecchia password,
     * controlla i nuovi dati e calcola l'hash della nuova password.
     */
    CredentialsChange prepareUpdate(String oldName, String oldPsw, String newName, String newPsw) {
        PasswordHash checked = authenticate(oldName, oldPsw);
        if ((newName == null && newPsw == null) || (newName != null && !valid(newName))
                || (newPsw != null && !valid(newPsw))) {
            throw new RequestException(ErrorCode.INVALID_USER_DATA);
        }
        return new CredentialsChange(oldName, checked, newName, newPsw == null ? null : PasswordHash.create(newPsw));
    }

    /**
     * Seconda metà, sotto il lock: applica il cambio se nel frattempo la password non è
     * cambiata. Il nome si può cambiare solo da scollegati, altrimenti la sessione aperta
     * resterebbe col nome vecchio.
     * @return true se il nome è cambiato
     */
    synchronized boolean apply(CredentialsChange change) {
        User user = requireUnchanged(change.oldName, change.checked);
        boolean rename = change.newName != null && !change.newName.equals(change.oldName);
        if (rename && users.containsKey(change.newName)) {
            throw new RequestException(ErrorCode.NAME_TAKEN);
        }
        if (rename && online.containsKey(change.oldName)) {
            throw new RequestException(ErrorCode.USER_ONLINE);
        }
        if (change.newHash != null) {
            user.passwordHash = change.newHash;
        }
        if (rename) {
            users.remove(change.oldName);
            user.name = change.newName;
            users.put(change.newName, user);
        }
        return rename;
    }

    synchronized Map<String, InetSocketAddress> onlineUsers() {
        return new HashMap<>(online);
    }

    /** Aggiorna le statistiche di chi ha appena concluso una partita (vinta, persa o a tempo scaduto). */
    synchronized void recordResult(String name, PlayerState player, PlayerStatus result) {
        User user = users.get(name);
        if (user == null) {
            return;
        }
        PlayerStats s = user.stats;
        s.puzzlesCompleted++;
        s.totalScore += player.score();
        String histogramKey;
        if (result == PlayerStatus.WON) {
            s.wins++;
            s.currentStreak++;
            s.maxStreak = Math.max(s.maxStreak, s.currentStreak);
            if (player.mistakes() == 0) {
                s.perfectPuzzles++;
            }
            histogramKey = String.valueOf(player.mistakes());
        } else if (result == PlayerStatus.LOST) {
            s.losses++;
            s.currentStreak = 0;
            histogramKey = "failed_4";
        } else {
            s.notFinished++;
            s.currentStreak = 0;
            histogramKey = "not_finished";
        }
        s.mistakeHistogram.merge(histogramKey, 1, Integer::sum);
    }

    /** Statistiche personali, con le percentuali di vittorie e sconfitte. */
    synchronized JsonObject playerStats(String name) {
        PlayerStats s = users.get(name).stats;
        JsonObject o = JsonUtils.GSON.toJsonTree(s).getAsJsonObject();
        o.addProperty("winRate", percent(s.wins, s.puzzlesCompleted));
        o.addProperty("lossRate", percent(s.losses, s.puzzlesCompleted));
        return o;
    }

    /**
     * Classifica per punteggio totale (a parità: più vittorie, poi nome).
     * Con playerName restituisce solo la riga di quel giocatore; altrimenti
     * i primi "top" giocatori (top <= 0 = tutti).
     */
    synchronized JsonObject leaderboard(String playerName, int top) {
        List<User> sorted = new ArrayList<>(users.values());
        sorted.sort(Comparator.comparingInt((User u) -> u.stats.totalScore).reversed()
                .thenComparing(Comparator.comparingInt((User u) -> u.stats.wins).reversed())
                .thenComparing(u -> u.name));
        JsonArray rows = new JsonArray();
        for (int i = 0; i < sorted.size(); i++) {
            User u = sorted.get(i);
            boolean wanted = playerName != null ? u.name.equals(playerName) : (top <= 0 || i < top);
            if (wanted) {
                JsonObject row = new JsonObject();
                row.addProperty("rank", i + 1);
                row.addProperty("name", u.name);
                row.addProperty("totalScore", u.stats.totalScore);
                row.addProperty("wins", u.stats.wins);
                rows.add(row);
            }
        }
        if (playerName != null && rows.size() == 0) {
            throw new RequestException(ErrorCode.PLAYER_NOT_FOUND);
        }
        JsonObject o = new JsonObject();
        o.add("leaderboard", rows);
        return o;
    }

    /**
     * Verifica nome e password e restituisce l'hash con cui la password è stata verificata.
     * Il lock serve solo per leggere l'hash: il calcolo, lento, avviene fuori.
     * Nome inesistente e password sbagliata danno lo stesso errore.
     */
    private PasswordHash authenticate(String name, String psw) {
        PasswordHash stored;
        synchronized (this) {
            User user = users.get(name);
            stored = user == null ? null : user.passwordHash;
        }
        if (!PasswordHash.check(stored, psw)) {
            throw new RequestException(ErrorCode.WRONG_CREDENTIALS);
        }
        return stored;
    }

    /**
     * Da chiamare col lock preso: l'utente esiste ancora e ha ancora la password appena
     * verificata (un cambio di password nel frattempo sostituisce l'oggetto PasswordHash).
     */
    private User requireUnchanged(String name, PasswordHash checked) {
        User user = users.get(name);
        if (user == null || user.passwordHash != checked) {
            throw new RequestException(ErrorCode.WRONG_CREDENTIALS);
        }
        return user;
    }

    /** Nomi e password: non vuoti e senza spazi (la CLI separa gli argomenti con gli spazi). */
    private static boolean valid(String s) {
        return s != null && s.matches("\\S+");
    }

    private static double percent(int part, int total) {
        return total == 0 ? 0.0 : Math.round(10000.0 * part / total) / 100.0;
    }
}
