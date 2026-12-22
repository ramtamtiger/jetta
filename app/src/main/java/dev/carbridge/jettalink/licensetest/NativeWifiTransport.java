package dev.carbridge.jettalink.licensetest;

import com.qinggan.qinglink.transProxy.Wifi.IWifiSenderInterface;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Local relay used by the QingLink SDK's Wi-Fi sender.
 *
 * The SDK's native Wi-Fi client connects to 127.0.0.1:<port>; this class relays
 * that socket to the head unit at <host>:<remotePort> (31313).
 */
public final class NativeWifiTransport implements IWifiSenderInterface {
    private final String host;
    private final int remotePort;
    private final InetAddress local;
    private final String token = "qinglink." + Long.toHexString(System.nanoTime());
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean notified = new AtomicBoolean();
    private final AtomicBoolean inboundNotified = new AtomicBoolean();
    private final AtomicLong rxBytes = new AtomicLong();
    private final AtomicLong txBytes = new AtomicLong();
    private final Runnable abandoned;
    private volatile Runnable inboundListener;

    private ServerSocket listener;
    private Socket remote;
    private Socket peer;
    private volatile String nativeHost;
    private volatile int port;
    private volatile String failure = "none";

    private NativeWifiTransport(String host, InetAddress local, int remotePort, Runnable abandoned) {
        this.host = host;
        this.local = local;
        this.remotePort = remotePort;
        this.abandoned = abandoned;
    }

    public static NativeWifiTransport prepare(String host, InetAddress local, Runnable abandoned) throws IOException {
        return prepare(host, local, 31313, abandoned);
    }

    public static NativeWifiTransport prepare(String host, InetAddress local, int port, Runnable abandoned) throws IOException {
        if (host == null || port < 1 || port > 65535) {
            throw new IOException("Invalid relay endpoint");
        }
        return new NativeWifiTransport(host, local, port, abandoned);
    }

    /** Called once when the first byte from the head unit reaches the relay. */
    public void setInboundListener(Runnable listener) {
        this.inboundListener = listener;
    }

    public void connect() throws IOException {
        connect(10000);
    }

    public void connect(int timeoutMs) throws IOException {
        requireAccess();
        final Socket socket = new Socket();
        synchronized (this) {
            if (closed.get()) {
                socket.close();
                throw new IOException("Relay cancelled");
            }
            this.remote = socket;
        }
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            if (local != null) {
                socket.bind(new InetSocketAddress(local, 0));
            }
            socket.connect(new InetSocketAddress(host, remotePort), Math.max(1, Math.min(10000, timeoutMs)));
            requireAccess();
            final ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            serverSocket.setSoTimeout(10000);
            synchronized (this) {
                if (closed.get()) {
                    serverSocket.close();
                    throw new IOException("Relay cancelled");
                }
                this.listener = serverSocket;
                this.port = serverSocket.getLocalPort();
                this.nativeHost = "127.0.0.1";
            }
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(serverSocket, socket);
                }
            }, "qinglink-wifi-relay");
            thread.setDaemon(true);
            thread.start();
        } catch (IOException | RuntimeException e) {
            disconnect();
            throw e;
        }
    }

    private void acceptLoop(ServerSocket serverSocket, final Socket remoteSocket) {
        try {
            final Socket accepted = serverSocket.accept();
            accepted.setTcpNoDelay(true);
            synchronized (this) {
                if (closed.get()) {
                    accepted.close();
                    return;
                }
                this.peer = accepted;
                requireAccess();
            }
            Thread rx = new Thread(new Runnable() {
                @Override
                public void run() {
                    copy(remoteSocket, accepted, "RX");
                }
            }, "qinglink-wifi-rx");
            rx.setDaemon(true);
            rx.start();
            copy(accepted, remoteSocket, "TX");
        } catch (IOException | RuntimeException e) {
            if (!closed.get()) {
                firstFailure("ACCEPT " + e);
            }
            abandon();
        }
    }

    private void copy(Socket source, Socket target, String direction) {
        try {
            InputStream in = source.getInputStream();
            OutputStream out = target.getOutputStream();
            byte[] buffer = new byte[16384];
            while (true) {
                requireAccess();
                int count = in.read(buffer);
                if (count < 0) {
                    break;
                }
                if ("RX".equals(direction)) {
                    rxBytes.addAndGet(count);
                } else {
                    txBytes.addAndGet(count);
                }
                if ("RX".equals(direction) && inboundNotified.compareAndSet(false, true)) {
                    Runnable listener = inboundListener;
                    if (listener != null) {
                        listener.run();
                    }
                }
                requireAccess();
                out.write(buffer, 0, count);
                out.flush();
            }
            firstFailure("EOF " + direction);
            abandon();
        } catch (IOException | RuntimeException e) {
            if (!closed.get()) {
                firstFailure("IO " + direction + " " + e);
            }
            abandon();
        }
    }

    public void requireAccess() throws IOException {
        if (closed.get()) {
            throw new IOException("QingLink relay closed");
        }
    }

    public synchronized String nativeHost() {
        String value = nativeHost;
        return value == null ? host : value;
    }

    public synchronized int port() {
        return port;
    }

    public String failure() {
        return failure;
    }

    /** Bytes received from the head unit (QingLink protocol + video acknowledgements). */
    public long rxBytes() {
        return rxBytes.get();
    }

    /** Bytes sent to the head unit (including the H.264 cast stream). */
    public long txBytes() {
        return txBytes.get();
    }

    private synchronized void firstFailure(String value) {
        if ("none".equals(failure)) {
            failure = value;
        }
    }

    @Override
    public String token() {
        return token;
    }

    @Override
    public String remoteIp() {
        return host;
    }

    @Override
    public synchronized void disconnect() {
        if (closed.compareAndSet(false, true)) {
            Socket[] sockets = {remote, peer};
            for (Socket socket : sockets) {
                if (socket != null) {
                    try {
                        socket.shutdownInput();
                    } catch (IOException ignored) {
                    }
                    try {
                        socket.shutdownOutput();
                    } catch (IOException ignored) {
                    }
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            ServerSocket server = listener;
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public void abandon() {
        disconnect();
        if (notified.compareAndSet(false, true) && abandoned != null) {
            abandoned.run();
        }
    }

    @Override
    public int send(byte[] data) {
        return -1;
    }

    @Override
    public byte[] recv(int length) {
        return null;
    }

    @Override
    public int sendDirectBuffer(ByteBuffer buffer, int length) {
        return -1;
    }

    @Override
    public int recvDirectBuffer(ByteBuffer buffer, int length) {
        return -1;
    }
}
