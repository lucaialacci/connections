package server;

import common.JsonUtils;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Avvio del server Connections. Thread attivi:
 *  - main: accetta le connessioni TCP e le affida al pool;
 *  - pool (al massimo thread.pool.size thread): un ClientHandler per ogni client collegato;
 *  - game-timer (in GameManager): chiude le partite allo scadere e salva periodicamente;
 *  - shutdown hook: all'arresto (Ctrl+C) fa l'ultimo salvataggio.
 */
public class ServerMain {

    public static void main(String[] args) {
        try {
            run();
        } catch (Exception e) {
            System.err.println("Errore del server: " + e);
            System.exit(1);
        }
    }

    private static void run() throws IOException {
        Properties cfg = JsonUtils.loadProperties("config/server.properties");
        int tcpPort = JsonUtils.intProperty(cfg, "tcp.port", 12345);
        int poolSize = JsonUtils.intProperty(cfg, "thread.pool.size", 16);

        UserService users = new UserService();
        GameManager game = new GameManager(
                new PuzzleRepository(Paths.get(cfg.getProperty("puzzles.file", "data/Connections_Data.json"))),
                users,
                JsonUtils.intProperty(cfg, "game.duration.seconds", 300),
                JsonUtils.intProperty(cfg, "udp.port", 12346),
                Paths.get(cfg.getProperty("state.file", "data/server_state.json")),
                Paths.get(cfg.getProperty("users.file", "data/users.json")));

        // Pool limitato senza coda: un thread per client collegato. Se sono tutti occupati
        // il nuovo client riceve subito SERVER_FULL invece di restare in attesa senza risposta.
        ExecutorService pool = new ThreadPoolExecutor(0, poolSize, 60, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>());

        try (ServerSocket server = new ServerSocket(tcpPort)) {
            game.start(JsonUtils.intProperty(cfg, "persist.interval.seconds", 60));
            Runtime.getRuntime().addShutdownHook(new Thread(game::shutdown));
            System.out.println("Server Connections avviato sulla porta TCP " + tcpPort
                    + " (massimo " + poolSize + " client contemporanei).");
            while (true) {
                Socket client = server.accept();
                try {
                    pool.execute(new ClientHandler(client, game, users));
                } catch (RejectedExecutionException e) {
                    refuse(client);
                }
            }
        }
    }

    /** Server pieno: rispondo con un errore e chiudo la connessione. */
    private static void refuse(Socket client) {
        try (Socket s = client;
             Writer out = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)) {
            out.write(ClientHandler.error("connect", Models.ErrorCode.SERVER_FULL) + "\n");
        } catch (IOException e) {
            // il client si è già disconnesso: niente da fare
        }
    }
}
