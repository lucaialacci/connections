package server;

import com.google.gson.annotations.SerializedName;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strutture dati del server: classi con soli campi che Gson converte da/verso JSON
 * (file dei puzzle, users.json, server_state.json).
 * Non sono thread-safe da sole: le modificano solo GameManager e UserService,
 * sotto i rispettivi lock.
 */
final class Models {

    /** Con 3 gruppi indovinati si vince (il quarto è implicito). */
    static final int GROUPS_TO_WIN = 3;
    /** Con 4 proposte sbagliate si perde. */
    static final int MAX_MISTAKES = 4;

    private Models() {
    }

    /** Situazione di un giocatore in una partita. */
    enum PlayerStatus { PLAYING, WON, LOST, TIMEOUT }

    /** Codici di errore del protocollo, ognuno con il messaggio mostrato all'utente. */
    enum ErrorCode {
        INVALID_REQUEST("Richiesta malformata: campi mancanti o di tipo errato"),
        UNKNOWN_OPERATION("Operazione sconosciuta"),
        INVALID_USER_DATA("Nome utente e password non possono essere vuoti o contenere spazi"),
        NAME_TAKEN("Nome utente gia' registrato"),
        WRONG_CREDENTIALS("Nome utente o password errati"),
        ALREADY_LOGGED_IN("Utente gia' collegato"),
        NOT_LOGGED_IN("Operazione disponibile solo dopo il login"),
        USER_ONLINE("Fai logout prima di cambiare nome utente"),
        INVALID_PROPOSAL("Proposta malformata: servono 4 parole distinte tra quelle ancora da raggruppare"),
        ALREADY_PROPOSED("Hai gia' proposto questo gruppo sbagliato"),
        PLAYER_GAME_OVER("Hai gia' concluso questa partita: attendi la prossima"),
        GAME_NOT_FOUND("Partita inesistente"),
        PLAYER_NOT_FOUND("Giocatore inesistente"),
        SERVER_FULL("Server pieno, riprova piu' tardi");

        final String message;

        ErrorCode(String message) {
            this.message = message;
        }
    }

    /** Un gruppo: 4 parole e il tema che le accomuna. */
    static class WordGroup {
        String theme;
        List<String> words = new ArrayList<>();
    }

    /** Un puzzle di Connections_Data.json: 4 gruppi da 4 parole. */
    static class GameDefinition {
        int gameId;
        List<WordGroup> groups = new ArrayList<>();
    }

    /** Utente registrato: la password è salvata solo come hash con salt. */
    static class User {
        String name;
        PasswordHash passwordHash;
        PlayerStats stats = new PlayerStats();

        User() {
        }

        User(String name, PasswordHash passwordHash) {
            this.name = name;
            this.passwordHash = passwordHash;
        }
    }

    /** Statistiche personali cumulative (requestPlayerStats). */
    static class PlayerStats {
        @SerializedName(value = "puzzlesCompleted", alternate = "gamesPlayed")
        int puzzlesCompleted;   // vinte + perse + non finite
        int wins;
        int losses;
        int notFinished;
        int currentStreak;      // vittorie consecutive
        int maxStreak;
        int perfectPuzzles;     // vinte con 0 errori
        int totalScore;         // somma dei punteggi: criterio della classifica
        // partite vinte con 0..3 errori, perse con 4 errori, non finite in tempo
        Map<String, Integer> mistakeHistogram = new LinkedHashMap<>();

        {
            for (String key : new String[] {"0", "1", "2", "3", "failed_4", "not_finished"}) {
                mistakeHistogram.put(key, 0);
            }
        }
    }

    /**
     * Stato di un giocatore in una partita. Si salvano solo i gruppi indovinati e le
     * proposte sbagliate: errori, punteggio ed esito si ricavano da questi,
     * quindi non possono mai essere incoerenti tra loro.
     */
    static class PlayerState {
        List<WordGroup> solvedGroups = new ArrayList<>();
        Set<String> wrongProposals = new HashSet<>();   // chiavi "A|B|C|D" (parole ordinate)

        int correct() {
            return solvedGroups.size();
        }

        int mistakes() {
            return wrongProposals.size();
        }

        /** +6 per ogni gruppo indovinato, -4 per ogni proposta sbagliata. */
        int score() {
            return 6 * correct() - 4 * mistakes();
        }

        PlayerStatus status(boolean gameActive) {
            if (correct() >= GROUPS_TO_WIN) {
                return PlayerStatus.WON;
            }
            if (mistakes() >= MAX_MISTAKES) {
                return PlayerStatus.LOST;
            }
            return gameActive ? PlayerStatus.PLAYING : PlayerStatus.TIMEOUT;
        }
    }

    /** Una partita globale, in corso o conclusa. */
    static class GameState {
        @SerializedName(value = "gameId", alternate = "currentGameId")
        int gameId;                     // univoco: cresce di 1 a ogni partita
        GameDefinition definition;      // il puzzle usato (contiene la soluzione)
        List<String> shuffledWords = new ArrayList<>();   // le 16 parole nell'ordine mostrato
        long startTimeMillis;
        boolean active;
        Map<String, PlayerState> players = new HashMap<>();   // nome utente -> stato
    }
}
