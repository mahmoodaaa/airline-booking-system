package com.project.notificationservice.delivery.smtp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only loopback SMTP dialogue. Synchronizes uncertainty at the final DATA reply. */
public final class ControlledSmtpServer implements AutoCloseable {
    public enum Mode { ACCEPT, TEMPORARY_RCPT, PERMANENT_RCPT, TEMPORARY_DATA, DROP_AFTER_DATA, HOLD_AFTER_DATA }
    public volatile Mode mode;
    public final CountDownLatch dataReceived = new CountDownLatch(1);
    public final CountDownLatch release = new CountDownLatch(1);
    public final AtomicInteger messages = new AtomicInteger();
    public final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final ServerSocket server;
    private final ExecutorService threads = Executors.newCachedThreadPool(task -> {
        var thread = new Thread(task, "test-smtp"); thread.setDaemon(true); return thread;
    });

    public ControlledSmtpServer(Mode mode) throws IOException {
        this.mode = mode;
        server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        threads.submit(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    sockets.add(socket);
                    threads.submit(() -> handle(socket));
                } catch (IOException ex) { if (!server.isClosed()) throw new IllegalStateException(ex); }
            }
        });
    }

    public int port() { return server.getLocalPort(); }

    private void handle(Socket socket) {
        try (socket;
             var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             var output = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8)) {
            socket.setSoTimeout(10000);
            reply(output, "220 loopback test SMTP");
            String line;
            while ((line = input.readLine()) != null) {
                if (line.startsWith("EHLO") || line.startsWith("HELO")) reply(output, "250 loopback");
                else if (line.startsWith("MAIL FROM:")) reply(output, "250 sender OK");
                else if (line.startsWith("RCPT TO:")) {
                    reply(output, mode == Mode.TEMPORARY_RCPT ? "451 temporary rejection"
                            : mode == Mode.PERMANENT_RCPT ? "550 permanent rejection" : "250 recipient OK");
                } else if (line.equals("DATA")) {
                    reply(output, "354 continue");
                    var body = new StringBuilder();
                    while ((line = input.readLine()) != null && !line.equals(".")) body.append(line).append("\n");
                    if (line == null) return;
                    bodies.add(body.toString());
                    messages.incrementAndGet();
                    dataReceived.countDown();
                    if (mode == Mode.DROP_AFTER_DATA) return;
                    if (mode == Mode.HOLD_AFTER_DATA) release.await(10, TimeUnit.SECONDS);
                    reply(output, mode == Mode.TEMPORARY_DATA ? "451 message not accepted" : "250 accepted");
                } else if (line.equals("QUIT")) { reply(output, "221 bye"); return; }
                else reply(output, "250 OK");
            }
        } catch (IOException ignored) {
            // Closing the fixture intentionally interrupts blocked clients.
        } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    private static void reply(PrintWriter out, String text) { out.print(text + "\r\n"); out.flush(); }

    @Override public void close() throws IOException {
        release.countDown();
        server.close();
        for (var socket : sockets) socket.close();
        threads.shutdownNow();
    }
}
