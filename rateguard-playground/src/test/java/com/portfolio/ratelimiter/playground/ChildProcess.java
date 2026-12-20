package com.portfolio.ratelimiter.playground;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** An application started in its own JVM, as in production, from a module's compiled classes. */
final class ChildProcess implements AutoCloseable {

    final int port;
    final Path log;
    private final Process process;

    ChildProcess(Path moduleClasses, String mainClass, Map<String, String> environment, String... args)
            throws IOException {
        if (!Files.isDirectory(moduleClasses)) {
            throw new IllegalStateException(moduleClasses.toAbsolutePath() + " is missing; run the tests from the "
                    + "repository root, e.g. mvn -pl rateguard-playground -am test");
        }
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        // Libraries only: this module's own classes and application.yml must not shadow the other module's.
        Path own = Path.of("target").toAbsolutePath();
        String libraries = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(entry -> !Path.of(entry).toAbsolutePath().startsWith(own))
                .collect(Collectors.joining(File.pathSeparator));
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                mainClass, "--server.port=" + port);
        builder.command().addAll(Arrays.asList(args));
        builder.environment().put("CLASSPATH", moduleClasses.toAbsolutePath() + File.pathSeparator + libraries);
        builder.environment().putAll(environment);
        log = Files.createTempFile(Path.of("target"), "child-", ".log");
        process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    ChildProcess awaitHealthy() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline && process.isAlive()) {
            try {
                if (PlaygroundInstance.send(port, "GET /actuator/health", "", "Host: localhost").status() == 200) {
                    return this;
                }
            } catch (IOException | RuntimeException notYet) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("child did not start:\n" + Files.readString(log));
    }

    @Override
    public void close() throws InterruptedException {
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
    }
}
