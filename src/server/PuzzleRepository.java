package server;

import com.google.gson.stream.JsonReader;
import common.JsonUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Legge i puzzle da Connections_Data.json in streaming con JsonReader: in memoria
 * c'è un solo puzzle alla volta, quindi il file può essere grande a piacere.
 * I puzzle si usano in ordine; finito il file si ricomincia dal primo.
 * La usa solo GameManager, sempre sotto il suo lock di scrittura.
 */
final class PuzzleRepository {
    private final Path file;
    private JsonReader reader;   // resta aperto tra una partita e l'altra

    PuzzleRepository(Path file) {
        this.file = file;
    }

    /** Restituisce il puzzle successivo del file. */
    Models.GameDefinition next() throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (reader == null) {
                reader = new JsonReader(Files.newBufferedReader(file, StandardCharsets.UTF_8));
                reader.beginArray();
            }
            if (reader.hasNext()) {
                return JsonUtils.GSON.fromJson(reader, Models.GameDefinition.class);
            }
            reader.close();   // fine dell'array: ricomincio dal primo puzzle
            reader = null;
        }
        throw new IOException("Nessun puzzle nel file " + file);
    }

    /** Salta n puzzle: al riavvio la rotazione riprende da dove era rimasta. */
    void skip(int n) throws IOException {
        for (int i = 0; i < n; i++) {
            next();
        }
    }
}
