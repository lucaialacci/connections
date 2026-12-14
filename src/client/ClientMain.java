package client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import common.JsonUtils;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Scanner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Client Connections a riga di comando. Thread:
 *  - main: legge i comandi, li invia al server (NioClient) e stampa le risposte;
 *  - UdpListener: stampa le notifiche asincrone del server appena arrivano.
 * Le stampe sono synchronized perché i due thread scrivono sulla stessa console.
 */
public class ClientMain {
    // una parola, oppure un testo tra virgolette: "ICE CUBE"
    private static final Pattern TOKEN = Pattern.compile("\"([^\"]*)\"|(\\S+)");

    public static void main(String[] args) {
        try {
            Properties cfg = JsonUtils.loadProperties("config/client.properties");
            String host = cfg.getProperty("server.host", "localhost");
            int port = JsonUtils.intProperty(cfg, "server.tcp.port", 12345);
            int timeout = JsonUtils.intProperty(cfg, "response.timeout.ms", 5000);

            UdpListener udp = new UdpListener(JsonUtils.intProperty(cfg, "client.udp.port", 0));
            udp.start();
            try (NioClient tcp = new NioClient(host, port)) {
                print("Connesso a " + host + ":" + port + " (notifiche UDP sulla porta " + udp.port() + ")");
                printHelp();
                commandLoop(tcp, udp.port(), timeout);
            }
        } catch (IOException e) {
            print("Errore: " + e.getMessage());
        }
    }

    private static void commandLoop(NioClient tcp, int udpPort, int timeout) throws IOException {
        Scanner in = new Scanner(System.in, "UTF-8");
        while (true) {
            prompt();
            if (!in.hasNextLine()) {
                return;
            }
            List<String> tokens = tokenize(in.nextLine());
            if (tokens.isEmpty()) {
                continue;
            }
            String command = tokens.get(0).toLowerCase(Locale.ROOT);
            if (command.equals("esci") || command.equals("exit")) {
                return;   // chiudendo la connessione il server fa logout da solo
            }
            if (command.equals("help")) {
                printHelp();
                continue;
            }
            JsonObject request;
            try {
                request = buildRequest(command, tokens.subList(1, tokens.size()), udpPort);
            } catch (IllegalArgumentException e) {
                print(e.getMessage());
                continue;
            }
            tcp.send(request.toString());
            print(JsonUtils.pretty(tcp.receive(timeout)));
        }
    }

    /** Traduce un comando della CLI nella richiesta JSON del protocollo. */
    private static JsonObject buildRequest(String command, List<String> args, int udpPort) {
        JsonObject req = new JsonObject();
        switch (command) {
            case "register":
                expect(args, 2, 2, "register NOME PASSWORD");
                req.addProperty("operation", "register");
                req.addProperty("name", args.get(0));
                req.addProperty("psw", args.get(1));
                break;
            case "updatecredentials":
                expect(args, 3, 4, "updateCredentials NOME PASSWORD NUOVO_NOME|- [NUOVA_PASSWORD]");
                req.addProperty("operation", "updateCredentials");
                req.addProperty("oldName", args.get(0));
                req.addProperty("oldPsw", args.get(1));
                if (!args.get(2).equals("-")) {
                    req.addProperty("newName", args.get(2));
                }
                if (args.size() == 4) {
                    req.addProperty("newPsw", args.get(3));
                }
                break;
            case "login":
                expect(args, 2, 2, "login NOME PASSWORD");
                req.addProperty("operation", "login");
                req.addProperty("username", args.get(0));
                req.addProperty("psw", args.get(1));
                req.addProperty("udpPort", udpPort);
                break;
            case "logout":
                req.addProperty("operation", "logout");
                break;
            case "submitproposal":
                expect(args, 4, 4, "submitProposal P1 P2 P3 P4");
                req.addProperty("operation", "submitProposal");
                JsonArray words = new JsonArray();
                for (String word : args) {
                    words.add(word);
                }
                req.add("words", words);
                break;
            case "requestgameinfo":
                expect(args, 0, 1, "requestGameInfo [ID_PARTITA]");
                req.addProperty("operation", "requestGameInfo");
                req.addProperty("gameId", args.isEmpty() ? -1 : number(args.get(0)));
                break;
            case "requestgamestats":
                expect(args, 0, 1, "requestGameStats [ID_PARTITA]");
                req.addProperty("operation", "requestGameStats");
                req.addProperty("gameId", args.isEmpty() ? -1 : number(args.get(0)));
                break;
            case "requestleaderboard":
                req.addProperty("operation", "requestLeaderboard");
                if (args.isEmpty()) {
                    req.addProperty("topPlayers", 0);   // 0 = classifica completa
                } else if (args.size() == 2 && args.get(0).equalsIgnoreCase("top")) {
                    req.addProperty("topPlayers", number(args.get(1)));
                } else if (args.size() == 1) {
                    req.addProperty("playerName", args.get(0));
                } else {
                    throw new IllegalArgumentException("Uso: requestLeaderboard [top K | NOME]");
                }
                break;
            case "requestplayerstats":
                req.addProperty("operation", "requestPlayerStats");
                break;
            default:
                throw new IllegalArgumentException("Comando sconosciuto: digita help");
        }
        return req;
    }

    private static void expect(List<String> args, int min, int max, String usage) {
        if (args.size() < min || args.size() > max) {
            throw new IllegalArgumentException("Uso: " + usage);
        }
    }

    private static int number(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Non e' un numero: " + s);
        }
    }

    /** Divide la riga in argomenti; il testo tra virgolette resta un solo argomento. */
    static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKEN.matcher(line);
        while (m.find()) {
            tokens.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        return tokens;
    }

    static synchronized void print(String text) {
        System.out.println(text);
    }

    private static synchronized void prompt() {
        System.out.print("> ");
        System.out.flush();
    }

    /** Chiamato dal thread UDP: stampa la notifica e ripropone il prompt. */
    static synchronized void printNotification(String text) {
        System.out.println();
        System.out.println("[Notifica] " + text);
        System.out.print("> ");
        System.out.flush();
    }

    private static void printHelp() {
        print("Comandi (un argomento con spazi va tra virgolette, es. \"ICE CUBE\"):\n"
                + "  register NOME PASSWORD\n"
                + "  updateCredentials NOME PASSWORD NUOVO_NOME|- [NUOVA_PASSWORD]   (- = nome invariato)\n"
                + "  login NOME PASSWORD\n"
                + "  logout\n"
                + "  submitProposal P1 P2 P3 P4\n"
                + "  requestGameInfo [ID_PARTITA]     (senza ID: partita in corso)\n"
                + "  requestGameStats [ID_PARTITA]\n"
                + "  requestLeaderboard [top K | NOME]\n"
                + "  requestPlayerStats\n"
                + "  help | esci");
    }
}
