package com.leetcode.leetcode.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Chạy javac/java trong container, không trên process Spring.
 * Timeout/memory vẫn cần — chúng là hạn mức, sandbox mới là ranh giới quyền.
 */
@Component
public class DockerSandbox {

    @Value("${judge.docker.image:eclipse-temurin:21-jdk}")
    private String image;

    @Value("${judge.timeout-seconds:5}")
    private int timeoutSeconds;

    // Giới hạn đọc tối đa 256 KB từ stdout/stderr để chống tấn công làm cạn kiệt
    // RAM (Heap Exhaustion / OOM)
    private static final int MAX_OUTPUT_BYTES = 256 * 1024;

    public String startContainer(Path workDir) throws IOException, InterruptedException {
        String containerName = "judge-" + UUID.randomUUID().toString().substring(0, 8);

        List<String> args = new ArrayList<>();
        args.add("docker");
        args.add("run");
        args.add("-d");
        args.add("--name=" + containerName);
        args.add("--rm");
        // Cô lập: không mạng, không thấy ổ máy trừ /work (:ro), siết RAM/CPU/số
        // process.
        args.add("--network=none");
        args.add("--memory=128m");
        args.add("--memory-swap=128m");
        args.add("--cpus=0.5");
        args.add("--pids-limit=64");
        args.add("--read-only");
        // /tmp và /build nằm trên RAM (tmpfs), không cho phép thực thi nhị phân
        // (noexec)
        args.add("--tmpfs");
        args.add("/tmp:rw,noexec,size=32m,nodev");
        args.add("--tmpfs");
        args.add("/build:rw,noexec,size=32m,nodev");
        args.add("--cap-drop=ALL");
        args.add("--security-opt");
        args.add("no-new-privileges:true");
        args.add("--workdir=/work");
        args.add("-v");
        args.add(workDir.toAbsolutePath() + ":/work:ro");
        args.add(image);
        // Giữ container sống tối đa 5 phút phòng trường hợp app Java chết đột ngột
        args.add("sleep");
        args.add("300");

        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(false);
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException(
                    "Docker chưa chạy. Cài Docker Desktop, mở app đó, rồi restart IDE. Chi tiết: " + e.getMessage(),
                    e);
        }

        boolean started = process.waitFor(timeoutSeconds + 90, TimeUnit.SECONDS);
        if (!started) {
            stopContainer(containerName);
            process.destroyForcibly();
            throw new IOException("Khởi động container chấm bài quá thời gian.");
        }

        String stderr = readStreamWithLimit(process.getErrorStream(), MAX_OUTPUT_BYTES);
        if (process.exitValue() != 0) {
            stopContainer(containerName);
            throw new IOException("Không thể khởi động container: " + stderr);
        }

        return containerName;
    }

    public String compile(String containerName, boolean hasSolution) throws IOException, InterruptedException {
        // Biên dịch từ /work (:ro) sang /build (tmpfs rw) để không ghi xuống máy host
        List<String> cmd = hasSolution
                ? List.of("javac", "-d", "/build", "/work/Main.java", "/work/Solution.java")
                : List.of("javac", "-d", "/build", "/work/Main.java");
        return execInContainer(containerName, null, timeoutSeconds + 90, cmd);
    }

    public String runProgram(String containerName, String input) throws IOException, InterruptedException {
        // Bọc lệnh timeout trong container để kill đúng tiến trình java khi 1 testcase
        // bị TLE
        List<String> cmd = List.of(
                "timeout", "-k", "1", String.valueOf(timeoutSeconds),
                "java", "-Xmx64m", "-Xms16m", "-cp", "/build", "Main");
        return execInContainer(containerName, input, timeoutSeconds + 2, cmd);
    }

    public void stopContainer(String containerName) {
        if (containerName == null || containerName.isBlank()) {
            return;
        }
        try {
            Process process = new ProcessBuilder("docker", "rm", "-f", containerName).start();
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        }
    }

    private String execInContainer(String containerName, String stdin, int waitSeconds, List<String> command)
            throws IOException, InterruptedException {
        List<String> args = new ArrayList<>();
        args.add("docker");
        args.add("exec");
        if (stdin != null) {
            args.add("-i");
        }
        args.add(containerName);
        args.addAll(command);

        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(false);
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException(
                    "Docker chưa chạy. Cài Docker Desktop, mở app đó, rồi restart IDE. Chi tiết: " + e.getMessage(),
                    e);
        }

        // Tự động đóng OutputStream bằng try-with-resources để gửi EOF cho Scanner
        try (OutputStream os = process.getOutputStream()) {
            if (stdin != null && !stdin.isEmpty()) {
                os.write(stdin.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException ignored) {
        }

        boolean finished = process.waitFor(waitSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return "Time Limit Exceeded";
        }

        String stdout = readStreamWithLimit(process.getInputStream(), MAX_OUTPUT_BYTES);
        String stderr = readStreamWithLimit(process.getErrorStream(), MAX_OUTPUT_BYTES);

        int exitCode = process.exitValue();
        // timeout trong container trả mã 124 (SIGTERM) hoặc 137 (SIGKILL khi quá hạn -k)
        if (exitCode == 124 || (exitCode == 137 && stderr.isBlank())) {
            return "Time Limit Exceeded";
        }

        if (exitCode != 0 && !stderr.isBlank()) {
            return stderr;
        }
        return stdout;
    }

    private static String readStreamWithLimit(InputStream stream, int maxBytes) throws IOException {
        try (ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int totalRead = 0;
            int n;
            while ((n = stream.read(chunk, 0, Math.min(chunk.length, maxBytes - totalRead))) > 0) {
                buffer.write(chunk, 0, n);
                totalRead += n;
                if (totalRead >= maxBytes) {
                    break;
                }
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
