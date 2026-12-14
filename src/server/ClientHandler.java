package server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import server.Models.ErrorCode;

/**
 * Gestisce la connessione TCP persistente di un client; ogni ClientHandler gira su
 * un thread del pool. Protocollo: il client invia una richiesta JSON per riga,
 * il server risponde con una riga JSON:
 *   {"status":"ok", "operation":..., ...dati}  oppure
 *   {"status":"error", "operation":..., "errorCode":..., "message":...}
 */
final class ClientHandler implements Runnable {
    private final Socket socket;
    private final GameManager game;
    private final UserService users;
    private String username;   // utente collegato su questa connessione (null = nessuno); lo usa solo questo thread

    ClientHandler(Socket socket, GameManager game, UserService users) {
        this.socket = socket;
        this.game = game;
        this.users = users;
    }

    @Override
    public void run() {
        try (Socket s = socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             Writer out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {   // null = il client ha chiuso la connessione
                out.write(handle(line) + "\n");
                out.flush();
            }
        } catch (IOException e) {
            // connessione interrotta: si chiude come un logout
        } finally {
            if (username != null) {
                users.logout(username);
            }
        }
    }

    /** Esegue una richiesta e restituisce sempre una risposta, anche se la richiesta è malformata. */
    private JsonObject handle(String line) {
        String operation = "unknown";
        try {
            JsonObject req = JsonParser.parseString(line).getAsJsonObject();
            operation = req.get("operation").getAsString();
            JsonObject resp = new JsonObject();
            resp.addProperty("status", "ok");
            resp.addProperty("operation", operation);
            JsonObject data = execute(operation, req);
            if (data != null) {
                for (Map.Entry<String, JsonElement> e : data.entrySet()) {
                    resp.add(e.getKey(), e.getValue());
                }
            }
            return resp;
        } catch (RequestException e) {
            return error(operation, e.code);
        } catch (RuntimeException e) {
            // JSON non valido, campo obbligatorio mancante o di tipo sbagliato
            return error(operation, ErrorCode.INVALID_REQUEST);
        }
    }

    private JsonObject execute(String operation, JsonObject req) {
        switch (operation) {
            case "register":
                users.register(string(req, "name"), string(req, "psw"));
                return null;
            case "updateCredentials":
                game.updateCredentials(string(req, "oldName"), string(req, "oldPsw"),
                        optionalString(req, "newName"), optionalString(req, "newPsw"));
                return null;
            case "login":
                return login(req);
            case "logout":
                users.logout(loggedUser());
                username = null;
                return null;
            case "submitProposal":
                return game.submitProposal(loggedUser(), words(req));
            case "requestGameInfo":
                return game.gameInfo(loggedUser(), gameId(req));
            case "requestGameStats":
                loggedUser();
                return game.gameStats(gameId(req));
            case "requestLeaderboard":
                loggedUser();
                int top = req.has("topPlayers") ? req.get("topPlayers").getAsInt() : 0;
                return users.leaderboard(optionalString(req, "playerName"), top);
            case "requestPlayerStats":
                return users.playerStats(loggedUser());
            default:
                throw new RequestException(ErrorCode.UNKNOWN_OPERATION);
        }
    }

    /** Login: la porta UDP (campo opzionale) più l'IP della connessione dicono dove mandare le notifiche. */
    private JsonObject login(JsonObject req) {
        if (username != null) {
            throw new RequestException(ErrorCode.ALREADY_LOGGED_IN);
        }
        String name = string(req, "username");
        InetSocketAddress udpAddress = req.has("udpPort")
                ? new InetSocketAddress(socket.getInetAddress(), req.get("udpPort").getAsInt())
                : null;
        users.login(name, string(req, "psw"), udpAddress);
        username = name;
        return game.join(name);
    }

    private String loggedUser() {
        if (username == null) {
            throw new RequestException(ErrorCode.NOT_LOGGED_IN);
        }
        return username;
    }

    /** Campo obbligatorio: se manca, l'eccezione diventa INVALID_REQUEST. */
    private static String string(JsonObject req, String key) {
        return req.get(key).getAsString();
    }

    private static String optionalString(JsonObject req, String key) {
        JsonElement value = req.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static int gameId(JsonObject req) {
        return req.has("gameId") ? req.get("gameId").getAsInt() : GameManager.CURRENT_GAME;
    }

    private static List<String> words(JsonObject req) {
        List<String> words = new ArrayList<>();
        for (JsonElement word : req.getAsJsonArray("words")) {
            words.add(word.getAsString());
        }
        return words;
    }

    static JsonObject error(String operation, ErrorCode code) {
        JsonObject o = new JsonObject();
        o.addProperty("status", "error");
        o.addProperty("operation", operation);
        o.addProperty("errorCode", code.name());
        o.addProperty("message", code.message);
        return o;
    }
}
