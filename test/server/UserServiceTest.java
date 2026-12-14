package server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import common.JsonUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import server.Models.ErrorCode;

/** Gestione delle password in UserService: hash con salt, login, cambio password, vecchi file. */
class UserServiceTest {

    private UserService users;

    @BeforeEach
    void createService() {
        users = new UserService();
    }

    @Test
    void passwordIsNeverSavedInClear() {
        users.register("ANNA", "segreta1");
        String json = users.toJson();
        assertFalse(json.contains("segreta1"));
        assertTrue(json.contains("passwordHash"));
    }

    @Test
    void samePasswordGivesDifferentHashes() {
        PasswordHash a = PasswordHash.create("uguale");
        PasswordHash b = PasswordHash.create("uguale");
        assertNotEquals(JsonUtils.GSON.toJson(a), JsonUtils.GSON.toJson(b), "ogni hash ha il suo salt");
        assertTrue(PasswordHash.check(a, "uguale"));
        assertTrue(PasswordHash.check(b, "uguale"));
        assertFalse(PasswordHash.check(a, "diversa"));
    }

    @Test
    void loginAcceptsOnlyTheRightPassword() {
        users.register("ANNA", "segreta1");
        assertError(ErrorCode.WRONG_CREDENTIALS, () -> users.login("ANNA", "sbagliata", null));
        users.login("ANNA", "segreta1", null);
        assertTrue(users.onlineUsers().containsKey("ANNA"));
    }

    @Test
    void unknownUserGetsTheSameErrorAsWrongPassword() {
        assertError(ErrorCode.WRONG_CREDENTIALS, () -> users.login("NESSUNO", "qualcosa", null));
    }

    @Test
    void changedPasswordReplacesTheOldOne() {
        users.register("ANNA", "segreta1");
        users.apply(users.prepareUpdate("ANNA", "segreta1", null, "nuova2"));
        assertError(ErrorCode.WRONG_CREDENTIALS, () -> users.login("ANNA", "segreta1", null));
        users.login("ANNA", "nuova2", null);
    }

    @Test
    void changeVerifiedBeforeAnotherChangeIsRejected() {
        users.register("ANNA", "segreta1");
        // due cambi verificati con la stessa password: il secondo arriva quando la password è già cambiata
        UserService.CredentialsChange first = users.prepareUpdate("ANNA", "segreta1", null, "nuova2");
        UserService.CredentialsChange second = users.prepareUpdate("ANNA", "segreta1", null, "nuova3");
        users.apply(first);
        assertError(ErrorCode.WRONG_CREDENTIALS, () -> users.apply(second));
        users.login("ANNA", "nuova2", null);
    }

    @Test
    void clearPasswordsFromOldFilesAreConvertedToHashes() {
        users.load("{\"users\":{\"MARIO\":{\"name\":\"MARIO\",\"password\":\"vecchia123\"}}}");
        String json = users.toJson();
        assertFalse(json.contains("vecchia123"));
        assertFalse(json.contains("\"password\""));
        users.login("MARIO", "vecchia123", null);
        assertEquals(0, users.playerStats("MARIO").get("wins").getAsInt());
    }

    private static void assertError(ErrorCode expected, Executable request) {
        assertEquals(expected, assertThrows(RequestException.class, request).code);
    }
}
