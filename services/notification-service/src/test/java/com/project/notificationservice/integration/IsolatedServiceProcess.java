package com.project.notificationservice.integration;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

/** Test-only actual service JVM. No copied producer/security code and no production datasource. */
public final class IsolatedServiceProcess implements AutoCloseable {
    private final String service;
    private final String mainClass;
    private final int port;
    private final Map<String,String> settings;
    private Process process;

    public IsolatedServiceProcess(String service,String mainClass,Map<String,String> settings) throws IOException {
        this.service=service; this.mainClass=mainClass; this.settings=settings;
        try(var socket=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) { port=socket.getLocalPort(); }
    }

    public int port() { return port; }

    public void start() throws IOException {
        Path module=Path.of("..",service).toAbsolutePath().normalize();
        Path classpath=module.resolve("target/e2e-classpath.txt");
        Path main=module.resolve("target/classes/"+mainClass.replace('.','/')+".class");
        if(!Files.isRegularFile(classpath)||!Files.isRegularFile(main)) {
            throw new IllegalStateException("Build E2E application artifacts/classpaths first; see SPRINT7_REFERENCE.md: "+service);
        }
        String separator=File.pathSeparator;
        String cp=module.resolve("target/classes")+separator+Path.of("../../common-lib/target/classes").toAbsolutePath()
                +separator+Files.readString(classpath).strip();
        String java=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")?"java.exe":"java").toString();
        List<String> command=new ArrayList<>(List.of(java,"-Xms64m","-Xmx256m","-cp",cp,mainClass,
                "--spring.config.location=classpath:/application.properties","--spring.profiles.active=notification-e2e",
                "--server.address=127.0.0.1","--server.port="+port,"--debug=false",
                "--logging.level.root=WARN","--logging.level.org.springframework.web=WARN",
                "--logging.level.org.hibernate.SQL=OFF","--spring.jpa.show-sql=false"));
        settings.forEach((key,value)->command.add("--"+key+"="+value));
        var builder=new ProcessBuilder(command).directory(module.toFile()).redirectErrorStream(true)
                .redirectOutput(Path.of("target", "pipeline-"+service+".log").toFile());
        // Do not inherit machine-local profiles, secrets, Flyway URLs or Java agents into test children.
        builder.environment().keySet().removeIf(key->{
            String name=key.toUpperCase(Locale.ROOT);
            return name.startsWith("SPRING_")||name.startsWith("STRIPE_")||name.startsWith("KAFKA_")
                    ||name.startsWith("JWT_")||name.equals("DB_PASSWORD")||name.equals("JAVA_TOOL_OPTIONS")
                    ||name.equals("JDK_JAVA_OPTIONS")||name.equals("_JAVA_OPTIONS");
        });
        process=builder.start();
        var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        try {
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200)).until(()->{
                if(!process.isAlive()) throw new IllegalStateException(service+" startup failed; inspect target/pipeline-"+service+".log");
                try {
                    var response=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/internal/__notification_e2e_ready__"))
                            .timeout(Duration.ofSeconds(1)).GET().build(),HttpResponse.BodyHandlers.discarding());
                    return response.statusCode()>=200&&response.statusCode()<500;
                } catch(IOException ex) { return false; }
            });
        } catch(RuntimeException ex) { close(); throw ex; }
    }

    @Override public void close() {
        if(process==null) return;
        process.destroy();
        try {
            if(!process.waitFor(10,TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS); }
        } catch(InterruptedException ex) { process.destroyForcibly(); Thread.currentThread().interrupt(); }
    }
}
