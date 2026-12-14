package server;

/**
 * Errore da restituire al client. Chi la lancia interrompe l'operazione;
 * ClientHandler la trasforma in una risposta {"status":"error", "errorCode":..., ...}.
 */
final class RequestException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final Models.ErrorCode code;

    RequestException(Models.ErrorCode code) {
        super(code.message);
        this.code = code;
    }
}
