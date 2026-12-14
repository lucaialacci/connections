package server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import common.JsonUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import server.Models.ErrorCode;
import server.Models.GameDefinition;
import server.Models.WordGroup;

/**
 * Regole di gioco di GameManager: punteggio, proposte non valide, proposte ripetute,
 * vittoria e sconfitta. Ogni test usa una partita nuova, con un puzzle noto scritto in
 * una cartella temporanea, e la porta UDP 0 (scelta dal sistema operativo).
 */
class GameManagerTest {

    private static final String PLAYER = "ANNA";
    private static final String[] PLANETS = {"MARTE", "VENERE", "GIOVE", "SATURNO"};
    private static final String[] STRINGS = {"VIOLINO", "CHITARRA", "ARPA", "VIOLA"};
    private static final String[] CHEESES = {"ASIAGO", "FONTINA", "PECORINO", "TALEGGIO"};
    private static final String[] COLOURS = {"ROSSO", "VERDE", "GIALLO", "BLU"};

    @TempDir
    Path dir;

    private UserService users;
    private GameManager game;

    @BeforeEach
    void startGame() throws IOException {
        GameDefinition puzzle = new GameDefinition();
        puzzle.groups.add(group("PIANETI", PLANETS));
        puzzle.groups.add(group("STRUMENTI A CORDA", STRINGS));
        puzzle.groups.add(group("FORMAGGI", CHEESES));
        puzzle.groups.add(group("COLORI", COLOURS));
        Path puzzles = dir.resolve("puzzles.json");
        Files.write(puzzles, JsonUtils.GSON.toJson(Collections.singletonList(puzzle)).getBytes(StandardCharsets.UTF_8));

        users = new UserService();
        game = new GameManager(new PuzzleRepository(puzzles), users, 600, 0,
                dir.resolve("server_state.json"), dir.resolve("users.json"));
        game.start(3600);
        game.join(PLAYER);
    }

    @AfterEach
    void stopGame() {
        game.shutdown();
    }

    @Test
    void correctGroupGivesSixPoints() {
        JsonObject r = propose(PLANETS);
        assertEquals("correct", r.get("result").getAsString());
        assertEquals("PIANETI", r.get("theme").getAsString());
        assertEquals(1, r.get("correctGroups").getAsInt());
        assertEquals(6, r.get("score").getAsInt());
        assertEquals(12, r.getAsJsonArray("remainingWords").size());
    }

    @Test
    void wrongProposalCostsFourPoints() {
        JsonObject r = propose("MARTE", "VENERE", "GIOVE", "ROSSO");
        assertEquals("wrong", r.get("result").getAsString());
        assertEquals(1, r.get("mistakes").getAsInt());
        assertEquals(-4, r.get("score").getAsInt());
    }

    @Test
    void scoreIsSixPerGroupMinusFourPerMistake() {
        propose(PLANETS);
        propose("VIOLINO", "CHITARRA", "ARPA", "ROSSO");
        propose(CHEESES);
        JsonObject r = propose("VIOLINO", "CHITARRA", "ARPA", "VERDE");
        assertEquals(2, r.get("correctGroups").getAsInt());
        assertEquals(2, r.get("mistakes").getAsInt());
        assertEquals(2 * 6 - 2 * 4, r.get("score").getAsInt());
    }

    @Test
    void wordsIgnoreCaseAndSurroundingSpaces() {
        JsonObject r = propose(" marte", "Venere ", "giove", "SATURNO");
        assertEquals("correct", r.get("result").getAsString());
    }

    @Test
    void malformedProposalIsRejectedWithoutPenalty() {
        assertError(ErrorCode.INVALID_PROPOSAL, () -> propose("MARTE", "VENERE", "GIOVE"));
        assertError(ErrorCode.INVALID_PROPOSAL, () -> propose("MARTE", "VENERE", "GIOVE", "SATURNO", "ROSSO"));
        assertError(ErrorCode.INVALID_PROPOSAL, () -> propose("MARTE", "VENERE", "GIOVE", "giove"));
        assertError(ErrorCode.INVALID_PROPOSAL, () -> propose("MARTE", "VENERE", "GIOVE", "PLUTONE"));

        JsonObject info = currentInfo();
        assertEquals(0, info.get("mistakes").getAsInt());
        assertEquals(0, info.get("score").getAsInt());
    }

    @Test
    void wordsOfASolvedGroupCannotBeProposedAgain() {
        propose(PLANETS);
        assertError(ErrorCode.INVALID_PROPOSAL, () -> propose(PLANETS));
        assertEquals(6, currentInfo().get("score").getAsInt());
    }

    @Test
    void repeatedWrongProposalIsNotCountedTwice() {
        propose("MARTE", "VENERE", "GIOVE", "ROSSO");
        // stesse parole in un altro ordine e in minuscolo: è la stessa proposta
        assertError(ErrorCode.ALREADY_PROPOSED, () -> propose("rosso", "giove", "venere", "marte"));

        JsonObject info = currentInfo();
        assertEquals(1, info.get("mistakes").getAsInt());
        assertEquals(-4, info.get("score").getAsInt());
    }

    @Test
    void threeGroupsWinAndShowTheSolution() {
        propose(PLANETS);
        propose(STRINGS);
        JsonObject r = propose(CHEESES);
        assertEquals("WON", r.get("playerStatus").getAsString());
        assertEquals(18, r.get("score").getAsInt());
        assertTrue(r.has("groups"), "dopo la vittoria la risposta contiene la soluzione");
        assertFalse(r.has("remainingWords"));
        assertEquals(1, r.get("playersWon").getAsInt());
        assertError(ErrorCode.PLAYER_GAME_OVER, () -> propose(COLOURS));
    }

    @Test
    void fourMistakesLoseTheGame() {
        propose("MARTE", "VENERE", "GIOVE", "ROSSO");
        propose("MARTE", "VENERE", "GIOVE", "VERDE");
        propose("MARTE", "VENERE", "GIOVE", "GIALLO");
        JsonObject r = propose("MARTE", "VENERE", "GIOVE", "BLU");
        assertEquals("LOST", r.get("playerStatus").getAsString());
        assertEquals(-16, r.get("score").getAsInt());
        assertError(ErrorCode.PLAYER_GAME_OVER, () -> propose(PLANETS));
    }

    @Test
    void finishedGameUpdatesPlayerStats() {
        users.register(PLAYER, "segreta");
        propose(PLANETS);
        propose(STRINGS);
        propose(CHEESES);

        JsonObject stats = users.playerStats(PLAYER);
        assertEquals(1, stats.get("puzzlesCompleted").getAsInt());
        assertEquals(1, stats.get("wins").getAsInt());
        assertEquals(1, stats.get("perfectPuzzles").getAsInt());
        assertEquals(18, stats.get("totalScore").getAsInt());
        assertEquals(1, stats.getAsJsonObject("mistakeHistogram").get("0").getAsInt());
    }

    // ------------------------------------------------------------------ supporto

    private JsonObject propose(String... words) {
        return game.submitProposal(PLAYER, Arrays.asList(words));
    }

    private JsonObject currentInfo() {
        return game.gameInfo(PLAYER, GameManager.CURRENT_GAME);
    }

    private static void assertError(ErrorCode expected, Executable request) {
        assertEquals(expected, assertThrows(RequestException.class, request).code);
    }

    private static WordGroup group(String theme, String[] words) {
        WordGroup g = new WordGroup();
        g.theme = theme;
        g.words.addAll(Arrays.asList(words));
        return g;
    }
}
