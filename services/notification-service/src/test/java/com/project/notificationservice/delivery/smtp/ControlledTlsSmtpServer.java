package com.project.notificationservice.delivery.smtp;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Loopback-only real TLS/SMTP AUTH fixture. No relay, external provider or real credentials. */
public final class ControlledTlsSmtpServer implements AutoCloseable {
    public final AtomicInteger connections=new AtomicInteger(),authentications=new AtomicInteger(),messages=new AtomicInteger();
    public final List<String> bodies=new CopyOnWriteArrayList<>();
    public volatile boolean dropAfterData;
    public volatile boolean temporaryData;
    private final ServerSocket server;
    private final SSLContext tls;
    private final boolean implicit,offerStarttls;
    private final List<Socket> sockets=new CopyOnWriteArrayList<>();
    private final ExecutorService threads=Executors.newCachedThreadPool(task->{var t=new Thread(task,"test-tls-smtp");t.setDaemon(true);return t;});

    public ControlledTlsSmtpServer(SSLContext tls,boolean implicit,boolean offerStarttls) throws IOException {
        this.tls=tls;this.implicit=implicit;this.offerStarttls=offerStarttls;
        server=implicit?tls.getServerSocketFactory().createServerSocket(0,10,InetAddress.getLoopbackAddress())
                :new ServerSocket(0,10,InetAddress.getLoopbackAddress());
        threads.submit(()->{while(!server.isClosed()) {try {var s=server.accept();sockets.add(s);connections.incrementAndGet();threads.submit(()->handle(s));}
            catch(IOException ex){if(!server.isClosed())throw new IllegalStateException(ex);}}});
    }
    public int port(){return server.getLocalPort();}
    private void handle(Socket initial) {
        Socket socket=initial;
        try {
            socket.setSoTimeout(5000);
            boolean secure=implicit,authenticated=false;
            if(implicit)((SSLSocket)socket).startHandshake();
            var input=reader(socket);var output=writer(socket);
            reply(output,"220 loopback TLS fixture");
            String line;
            while((line=input.readLine())!=null) {
                if(line.startsWith("EHLO")||line.startsWith("HELO")) {
                    reply(output,"250-localhost");
                    if(!secure&&offerStarttls)reply(output,"250-STARTTLS");
                    reply(output,secure?"250 AUTH PLAIN":"250 OK");
                } else if(line.equals("STARTTLS")&&offerStarttls&&!secure) {
                    reply(output,"220 start TLS");
                    var encrypted=(SSLSocket)tls.getSocketFactory().createSocket(socket,"localhost",socket.getPort(),true);
                    encrypted.setUseClientMode(false);encrypted.setSoTimeout(5000);encrypted.startHandshake();
                    socket=encrypted;sockets.add(socket);secure=true;input=reader(socket);output=writer(socket);
                } else if(line.startsWith("AUTH PLAIN")) {
                    authentications.incrementAndGet();
                    String encoded=line.length()>11?line.substring(11).strip():"";
                    if(encoded.isEmpty()){reply(output,"334 ");encoded=input.readLine();}
                    String credentials=new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8);
                    authenticated=secure&&(credentials.equals("\0fixture-user\0fixture-password")
                            ||credentials.equals("fixture-user\0fixture-user\0fixture-password"));
                    reply(output,authenticated?"235 authenticated":"535 rejected");
                } else if(line.startsWith("MAIL FROM:")||line.startsWith("RCPT TO:")) reply(output,authenticated?"250 OK":"530 authentication required");
                else if(line.equals("DATA")&&authenticated) {
                    reply(output,"354 continue");var body=new StringBuilder();
                    while((line=input.readLine())!=null&&!line.equals("."))body.append(line).append("\n");
                    if(line==null)return;
                    bodies.add(body.toString());messages.incrementAndGet();
                    if(dropAfterData)return;
                    reply(output,temporaryData?"451 not accepted":"250 accepted");
                } else if(line.equals("QUIT")){reply(output,"221 bye");return;}
                else reply(output,"250 OK");
            }
        } catch(IOException|RuntimeException ignored) { /* expected certificate/hostname/auth failures */ }
        finally {try{socket.close();}catch(IOException ignored){}}
    }
    private static BufferedReader reader(Socket socket)throws IOException{return new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8));}
    private static PrintWriter writer(Socket socket)throws IOException{return new PrintWriter(socket.getOutputStream(),false,StandardCharsets.UTF_8);}
    private static void reply(PrintWriter writer,String line){writer.print(line+"\r\n");writer.flush();}
    @Override public void close()throws IOException{server.close();for(var socket:sockets)socket.close();threads.shutdownNow();}

    /** Exact test-certificate trust, never a trust-all manager or mail.smtp.ssl.trust bypass. */
    public static final class Material implements AutoCloseable {
        public final SSLContext server,client;
        private final Path directory;
        public Material() throws Exception {
            directory=Files.createTempDirectory("notification-smtp-tls-");Path file=directory.resolve("fixture.p12");
            String keytool=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"keytool.exe":"keytool").toString();
            var process=new ProcessBuilder(keytool,"-genkeypair","-alias","fixture","-keyalg","RSA","-keysize","2048",
                    "-validity","2","-dname","CN=localhost","-ext","SAN=dns:localhost","-storetype","PKCS12",
                    "-keystore",file.toString(),"-storepass","public-test-password","-keypass","public-test-password","-noprompt")
                    .redirectErrorStream(true).redirectOutput(directory.resolve("keytool.log").toFile()).start();
            if(!process.waitFor(20,TimeUnit.SECONDS)||process.exitValue()!=0){process.destroyForcibly();throw new IllegalStateException("Test TLS key generation failed");}
            var keys=KeyStore.getInstance("PKCS12");try(var input=Files.newInputStream(file)){keys.load(input,"public-test-password".toCharArray());}
            var keyManagers=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());keyManagers.init(keys,"public-test-password".toCharArray());
            server=SSLContext.getInstance("TLS");server.init(keyManagers.getKeyManagers(),null,null);
            var trust=KeyStore.getInstance(KeyStore.getDefaultType());trust.load(null,null);trust.setCertificateEntry("fixture",keys.getCertificate("fixture"));
            var managers=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());managers.init(trust);
            client=SSLContext.getInstance("TLS");client.init(null,managers.getTrustManagers(),null);
        }
        @Override public void close()throws IOException{try(var paths=Files.walk(directory)){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}}
    }
}
