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

    public String compile(Path workDir) throws IOException, InterruptedException {
        return compile(workDir, false);
    }

    public String compile(Path workDir, boolean hasSolution) throws IOException, InterruptedException {
        // Compile cần ghi file .class vào workDir nên cần quyền ghi (rw)
        List<String> cmd = hasSolution
                ? List.of("javac", "Main.java", "Solution.java")
                : List.of("javac", "Main.java");
        return exec(workDir, null, timeoutSeconds + 90, cmd, false);
    }

    public String runProgram(Path workDir, String input) throws IOException, InterruptedException {
        // Run chỉ đọc Main.class, bắt buộc mount read-only (:ro) để chống code độc hại
        // ghi tràn ổ cứng máy host
        return exec(workDir, input, timeoutSeconds, List.of("java", "-Xmx64m", "-Xms16m", "Main"), true);
    }

    private String exec(Path workDir, String stdin, int waitSeconds, List<String> command, boolean readOnlyWorkDir)
            throws IOException, InterruptedException {
        String containerName = "judge-" + UUID.randomUUID().toString().substring(0, 8);

        List<String> args = new ArrayList<>();
        args.add("docker");
        args.add("run");
        args.add("--name=" + containerName);
        args.add("--rm");
        args.add("-i");
        // Cô lập: không mạng, không thấy ổ máy trừ /work, siết RAM/CPU/số process.
        args.add("--network=none");
        args.add("--memory=128m");
        args.add("--memory-swap=128m");
        args.add("--cpus=0.5");
        args.add("--pids-limit=64");
        args.add("--read-only");
        // /tmp không cho phép thực thi nhị phân (noexec)
        args.add("--tmpfs");
        args.add("/tmp:rw,noexec,size=32m,nodev");
        args.add("--cap-drop=ALL");
        args.add("--security-opt");
        args.add("no-new-privileges:true");
        args.add("--workdir=/work");
        args.add("-v");
        String volumeMount = readOnlyWorkDir
                ? workDir.toAbsolutePath() + ":/work:ro"
                : workDir.toAbsolutePath() + ":/work:rw";
        args.add(volumeMount);
        args.add(image);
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

        // Tự động đóng OutputStream bằng try-with-resources để tránh cảnh báo Resource
        // Leak của IDE
        try (OutputStream os = process.getOutputStream()) {
            if (stdin != null && !stdin.isEmpty()) {
                os.write(stdin.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException ignored) {
        }

        boolean finished = process.waitFor(waitSeconds, TimeUnit.SECONDS);
        if (!finished) {
            // QUAN TRỌNG: Cưỡng chế xoá container trong Docker daemon khi TLE
            forceRemoveContainer(containerName);
            process.destroyForcibly();
            return "Time Limit Exceeded";
        }

        String stdout = readStreamWithLimit(process.getInputStream(), MAX_OUTPUT_BYTES);
        String stderr = readStreamWithLimit(process.getErrorStream(), MAX_OUTPUT_BYTES);

        if (process.exitValue() != 0 && !stderr.isBlank()) {
            return stderr;
        }
        return stdout;
    }

    private void forceRemoveContainer(String containerName) {
        try {
            Process process = new ProcessBuilder("docker", "rm", "-f", containerName).start();
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        }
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
