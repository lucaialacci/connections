package common;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** Funzioni di supporto usate da client e server: Gson, file JSON e file di configurazione. */
public final class JsonUtils {

    /**
     * Gson con indentazione: per i file su disco e per stampare le risposte nel client.
     * Senza escaping HTML, altrimenti apostrofi e "=" diventerebbero ' e =.
     */
    public static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private JsonUtils() {
    }

    /** Legge un file .properties (i parametri non si passano da riga di comando). */
    public static Properties loadProperties(String file) throws IOException {
        Properties props = new Properties();
        try (Reader in = Files.newBufferedReader(Paths.get(file), StandardCharsets.UTF_8)) {
            props.load(in);
        }
        return props;
    }

    /** Legge un parametro intero, con valore di default se manca. */
    public static int intProperty(Properties props, String key, int defaultValue) {
        return Integer.parseInt(props.getProperty(key, String.valueOf(defaultValue)).trim());
    }

    public static String readFile(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * Scrive prima su un file temporaneo e poi lo rinomina sopra quello vecchio:
     * se il server si ferma a metà scrittura, il file precedente resta integro.
     */
    public static void writeFile(Path file, String content) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Riformatta una riga JSON con indentazione (se non è JSON la restituisce com'è). */
    public static String pretty(String json) {
        try {
            return GSON.toJson(JsonParser.parseString(json));
        } catch (JsonParseException e) {
            return json;
        }
    }
}
