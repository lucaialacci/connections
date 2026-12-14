package server;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Password salvata come hash PBKDF2 (HMAC-SHA512) con un salt casuale per ogni utente:
 * su disco non finisce mai la password in chiaro, e due utenti con la stessa password
 * hanno hash diversi. Algoritmo e iterazioni sono salvati insieme all'hash, così in
 * futuro si possono aumentare senza invalidare le password già registrate.
 *
 * Il calcolo è lento di proposito (rende costosi i tentativi a forza bruta su un file
 * rubato): create e check vanno chiamati fuori dai lock.
 * Un oggetto non cambia dopo la creazione: cambiare password vuol dire crearne uno nuovo.
 */
final class PasswordHash {
    private static final String ALGORITHM = "PBKDF2WithHmacSHA512";
    /** Iterazioni consigliate da OWASP per PBKDF2-HMAC-SHA512. */
    private static final int ITERATIONS = 210_000;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 512;
    private static final SecureRandom RANDOM = new SecureRandom();
    /**
     * Termine di confronto per i nomi non registrati: il controllo richiede lo stesso
     * tempo, quindi dai tempi di risposta non si capisce se un nome esiste.
     */
    private static final PasswordHash UNKNOWN_USER = create("nome-non-registrato");

    // impostati alla creazione o da Gson al caricamento, poi mai modificati
    private String algorithm;
    private int iterations;
    private String salt;   // Base64
    private String hash;   // Base64

    /** Per Gson. */
    private PasswordHash() {
    }

    /** Hash di una nuova password, con un salt casuale. */
    static PasswordHash create(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        PasswordHash h = new PasswordHash();
        h.algorithm = ALGORITHM;
        h.iterations = ITERATIONS;
        h.salt = Base64.getEncoder().encodeToString(salt);
        h.hash = Base64.getEncoder().encodeToString(pbkdf2(ALGORITHM, password, salt, ITERATIONS, HASH_BITS));
        return h;
    }

    /**
     * Controlla una password rispetto all'hash salvato (stored = null: utente inesistente).
     * Il confronto finale è a tempo costante (MessageDigest.isEqual).
     */
    static boolean check(PasswordHash stored, String password) {
        if (password == null || password.isEmpty()) {
            return false;
        }
        PasswordHash target = stored != null ? stored : UNKNOWN_USER;
        byte[] expected = Base64.getDecoder().decode(target.hash);
        byte[] actual = pbkdf2(target.algorithm, password, Base64.getDecoder().decode(target.salt),
                target.iterations, expected.length * 8);
        return MessageDigest.isEqual(expected, actual) && stored != null;
    }

    private static byte[] pbkdf2(String algorithm, String password, byte[] salt, int iterations, int bits) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, bits);
        try {
            return SecretKeyFactory.getInstance(algorithm).generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Algoritmo non disponibile: " + algorithm, e);
        } finally {
            spec.clearPassword();
        }
    }
}
