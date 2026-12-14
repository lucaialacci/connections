package client;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * Connessione TCP persistente verso il server, gestita con NIO: SocketChannel
 * non bloccante + Selector + ByteBuffer. Ogni messaggio è una riga JSON terminata da '\n'.
 */
final class NioClient implements Closeable {
    private final SocketChannel channel;
    private final Selector selector;
    private final ByteBuffer buffer = ByteBuffer.allocate(8192);
    // byte ricevuti ma non ancora formanti una riga completa (accumulo i byte, non le stringhe,
    // così un carattere UTF-8 diviso tra due letture non si rompe)
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    NioClient(String host, int port) throws IOException {
        channel = SocketChannel.open(new InetSocketAddress(host, port));   // connect bloccante
        channel.configureBlocking(false);                                   // poi non bloccante
        selector = Selector.open();
        channel.register(selector, SelectionKey.OP_READ);
    }

    /** Invia una richiesta (una riga). */
    void send(String line) throws IOException {
        ByteBuffer out = ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8));
        while (out.hasRemaining()) {
            channel.write(out);
        }
    }

    /** Attende la prossima riga dal server, al massimo timeoutMillis. */
    String receive(long timeoutMillis) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            String line = nextLine();
            if (line != null) {
                return line;
            }
            long wait = deadline - System.currentTimeMillis();
            if (wait <= 0) {
                throw new SocketTimeoutException("il server non risponde");
            }
            selector.select(wait);
            Iterator<SelectionKey> it = selector.selectedKeys().iterator();
            while (it.hasNext()) {
                SelectionKey key = it.next();
                it.remove();
                if (key.isReadable()) {
                    buffer.clear();
                    int read = channel.read(buffer);
                    if (read < 0) {
                        throw new EOFException("connessione chiusa dal server");
                    }
                    pending.write(buffer.array(), 0, read);
                }
            }
        }
    }

    /** Estrae una riga completa dai byte ricevuti, oppure null se non è ancora arrivata tutta. */
    private String nextLine() {
        byte[] data = pending.toByteArray();
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\n') {
                pending.reset();
                pending.write(data, i + 1, data.length - i - 1);
                return new String(data, 0, i, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        selector.close();
        channel.close();
    }
}
