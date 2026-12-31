package com.leetcode.leetcode.service;

import com.leetcode.leetcode.entity.Problem;
import com.leetcode.leetcode.entity.Submission;
import com.leetcode.leetcode.entity.SubmissionResult;
import com.leetcode.leetcode.entity.Testcase;
import com.leetcode.leetcode.entity.TestcaseResult;
import com.leetcode.leetcode.entity.User;
import com.leetcode.leetcode.repository.ProblemRepository;
import com.leetcode.leetcode.repository.SubmissionRepository;
import com.leetcode.leetcode.repository.TestCaseRepository;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Service
public class JudgeService {

    @Autowired
    TestCaseRepository testcaseRepository;

    @Autowired
    ProblemRepository problemRepository;

    @Autowired
    SubmissionRepository submissionRepository;

    @Autowired
    DockerSandbox dockerSandbox;

    private final Semaphore containerSemaphore;
    private final ExecutorService judgeExecutor;
    private final Map<Long, SubmissionResult> resultCache = new ConcurrentHashMap<>();

    public JudgeService(@Value("${judge.max-concurrent-containers:4}") int maxConcurrentContainers) {
        int max = Math.max(1, maxConcurrentContainers);
        this.containerSemaphore = new Semaphore(max, true);
        this.judgeExecutor = Executors.newFixedThreadPool(max);
    }

    /**
     * Đẩy bài nộp vào hàng đợi để chấm bất đồng bộ.
     */
    public void submitAsync(Long submissionId, Long problemId, String sourceCode) {
        judgeExecutor.submit(() -> {
            try {
                SubmissionResult result = judge(problemId, sourceCode);
                resultCache.put(submissionId, result);
                updateSubmissionStatus(submissionId, result.getResult());
            } catch (Exception e) {
                SubmissionResult errorResult = new SubmissionResult(
                        "ERROR",
                        List.of(new TestcaseResult(1, "ERROR", "-", "-", "Lỗi hệ thống: " + e.getMessage())));
                resultCache.put(submissionId, errorResult);
                updateSubmissionStatus(submissionId, "ERROR");
            }
        });
    }

    public SubmissionResult getCachedResult(Long submissionId) {
        return resultCache.get(submissionId);
    }

    private void updateSubmissionStatus(Long submissionId, String status) {
        submissionRepository.findById(submissionId).ifPresent(submission -> {
            submission.setResult(status);
            submissionRepository.save(submission);
        });
    }

    @PreDestroy
    public void shutdown() {
        judgeExecutor.shutdownNow();
    }

    /**
     * Chấm bài và lưu lịch sử bài nộp vào DB.
     */
    public SubmissionResult judge(String sourceCode, User user, Problem problem) {
        SubmissionResult result = judge(problem.getId(), sourceCode);

        Submission submission = new Submission();
        submission.setSourceCode(sourceCode);
        submission.setUser(user);
        submission.setProblem(problem);
        submission.setResult(result.getResult());

        submissionRepository.save(submission);

        return result;
    }

    /**
     * Dùng để chạy đơn lẻ 1 lần kiểm thử (ví dụ phục vụ unit test).
     */
    public String run(String sourceCode, String input) {
        Path dir = null;
        String containerName = null;
        boolean permitAcquired = false;
        try {
            containerSemaphore.acquire();
            permitAcquired = true;

            dir = Files.createTempDirectory("judge");

            Path codeFile = dir.resolve("Main.java");
            Files.writeString(codeFile, sourceCode);
            makeReadableForDocker(dir);

            containerName = dockerSandbox.startContainer(dir);

            String compileOutput = dockerSandbox.compile(containerName, false);
            if (compileOutput != null && !compileOutput.isBlank()) {
                return compileOutput;
            }

            return dockerSandbox.runProgram(containerName, input);

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException(e);
        } finally {
            dockerSandbox.stopContainer(containerName);
            cleanupTempDir(dir);
            if (permitAcquired) {
                containerSemaphore.release();
            }
        }
    }

    /**
     * Chấm bài tối ưu & an toàn qua Docker Sandbox:
     * 1. Biên dịch 1 lần duy nhất (Compile Once).
     * 2. Nếu lỗi biên dịch -> trả về CE ngay, không phí tài nguyên chạy các
     * testcase.
     * 3. Tái sử dụng Main.class đã biên dịch để chạy các testcase với quyền mount
     * read-only.
     */
    public SubmissionResult judge(Long problemId, String sourceCode) {
        List<Testcase> tests = testcaseRepository.findByProblemId(problemId);

        Problem problem = problemRepository.findById(problemId).orElse(null);
        boolean functionMode = problem != null
                && problem.getDriverCode() != null
                && !problem.getDriverCode().isBlank();

        Path dir = null;
        String containerName = null;
        boolean permitAcquired = false;
        try {
            // Giới hạn số container chạy song song để tránh quá tải Docker
            containerSemaphore.acquire();
            permitAcquired = true;

            dir = Files.createTempDirectory("judge");

            if (functionMode) {
                Files.writeString(dir.resolve("Solution.java"), sourceCode);
                Files.writeString(dir.resolve("Main.java"), problem.getDriverCode());
            } else {
                Files.writeString(dir.resolve("Main.java"), sourceCode);
            }
            makeReadableForDocker(dir);

            // Mở 1 container duy nhất dùng chung cho bước compile và toàn bộ testcase
            containerName = dockerSandbox.startContainer(dir);

            // Bước 1: Biên dịch 1 lần duy nhất
            String compileOutput = dockerSandbox.compile(containerName, functionMode);
            if (compileOutput != null && !compileOutput.isBlank()) {
                // Lỗi biên dịch -> kết thúc ngay lập tức với mã CE (Compile Error)
                return new SubmissionResult("CE", List.of(new TestcaseResult(
                        1,
                        "CE",
                        "-",
                        "-",
                        compileOutput)));
            }

            // Bước 2: Chạy qua các testcases trong cùng 1 container (Fail-fast: dừng ngay ở
            // lỗi đầu tiên)
            List<TestcaseResult> results = new ArrayList<>();
            String finalResult = "AC";
            int index = 1;

            for (Testcase testcase : tests) {
                String input = testcase.getInput() == null ? "" : testcase.getInput();
                String output = dockerSandbox.runProgram(containerName, input);

                if (output.trim().contains("Time Limit Exceeded")) {
                    finalResult = "TLE";
                    results.add(new TestcaseResult(
                            index,
                            "TLE",
                            input,
                            testcase.getExpectedOutput(),
                            "Time Limit Exceeded"));
                    break;
                } else if (!normalize(output).equals(normalize(testcase.getExpectedOutput()))) {
                    finalResult = "WA";
                    results.add(new TestcaseResult(
                            index,
                            "Failed",
                            input,
                            testcase.getExpectedOutput(),
                            output));
                    break;
                } else {
                    results.add(new TestcaseResult(
                            index,
                            "Passed",
                            input,
                            testcase.getExpectedOutput(),
                            output));
                }

                index++;
            }

            return new SubmissionResult(finalResult, results);

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException("Lỗi trong quá trình chấm bài: " + e.getMessage(), e);
        } finally {
            dockerSandbox.stopContainer(containerName);
            cleanupTempDir(dir);
            if (permitAcquired) {
                containerSemaphore.release();
            }
        }
    }

    /**
     * Trên Linux, Files.createTempDirectory tạo thư mục quyền 700 (chỉ owner đọc được).
     * Khi Docker dùng --cap-drop=ALL, container mất CAP_DAC_OVERRIDE nên cần cấp
     * quyền đọc cho thư mục (755) và file (644). Bỏ qua trên Windows.
     */
    private void makeReadableForDocker(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
            try (var stream = Files.list(dir)) {
                stream.forEach(p -> {
                    try {
                        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-r--r--"));
                    } catch (IOException | UnsupportedOperationException ignored) {
                    }
                });
            }
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    private void cleanupTempDir(Path dir) {
        if (dir != null) {
            try {
                Files.walk(dir)
                        .sorted(Comparator.reverseOrder())
                        .forEach(p -> p.toFile().delete());
            } catch (IOException ignored) {
            }
        }
    }

    private String normalize(String s) {
        return s == null ? "" : s.trim().replace("\r\n", "\n");
    }
}
