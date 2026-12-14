package client;

import common.JsonUtils;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/**
 * Thread che riceve le notifiche UDP del server (fine partita, nuova partita)
 * e le stampa appena arrivano, senza aspettare il comando successivo.
 * È daemon: termina da solo quando il client esce.
 */
final class UdpListener extends Thread {
    private final DatagramSocket socket;

    UdpListener(int port) throws SocketException {
        super("UdpListener");
        setDaemon(true);
        socket = new DatagramSocket(port);   // porta 0 = scelta dal sistema operativo
    }

    /** Porta effettiva, da comunicare al server nel login. */
    int port() {
        return socket.getLocalPort();
    }

    @Override
    public void run() {
        byte[] buffer = new byte[65507];   // dimensione massima di un datagramma UDP
        while (true) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);   // bloccante
            } catch (IOException e) {
                return;
            }
            String json = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
            ClientMain.printNotification(JsonUtils.pretty(json));
        }
    }
}
