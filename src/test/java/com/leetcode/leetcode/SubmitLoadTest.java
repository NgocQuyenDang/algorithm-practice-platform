package com.leetcode.leetcode;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Load test chạy thủ công (không chạy tự động trong {@code mvn test}):
 * Mô phỏng 100 request POST /problem/{id}/submit gửi đồng thời tới localhost.
 *
 * Cách chạy:
 * 1. Bật MySQL, Docker Desktop và chạy Spring Boot app ở http://localhost:8080
 * 2. Chỉnh PROBLEM_ID / USERNAME / PASSWORD / SOURCE_CODE nếu cần
 * 3. Bấm Run hàm main() trong IDE
 */
public class SubmitLoadTest {

    private static final String BASE_URL = "http://localhost:8080";
    private static final long PROBLEM_ID = 1L;
    private static final String USERNAME = "dangn";
    private static final String PASSWORD = "123456";
    private static final int TOTAL_REQUESTS = 100;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);

    private static final String SOURCE_CODE = """
            class Solution {
                public int sum(int a, int b) {
                    // Viết code của bạn ở đây
                    return a + b;
                }
            }
            """;

    private static final Pattern CSRF_PATTERN = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");

    public static void main(String[] args) throws Exception {
        CookieManager cookieManager = new CookieManager();
        cookieManager.setCookiePolicy(CookiePolicy.ACCEPT_ALL);

        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        // Bước 1: Lấy CSRF token và đăng nhập để có session hợp lệ
        String loginPageHtml = get(client, BASE_URL + "/login").body();
        String loginCsrf = extractCsrf(loginPageHtml);

        String loginForm = formData(Map.of(
                "username", USERNAME,
                "password", PASSWORD,
                "_csrf", loginCsrf));
        HttpResponse<String> loginRes = postForm(client, BASE_URL + "/login", loginForm);
        String location = loginRes.headers().firstValue("Location").orElse("");
        if (loginRes.statusCode() != 302 || !location.contains("/home")) {
            throw new IllegalStateException(
                    "Đăng nhập thất bại! status=" + loginRes.statusCode() + ", Location=" + location);
        }
        System.out.println("Đăng nhập thành công với user=" + USERNAME);

        // Bước 2: Mở trang submit để lấy CSRF token cho form nộp bài
        String submitPageHtml = get(client, BASE_URL + "/problem/" + PROBLEM_ID).body();
        String submitCsrf = extractCsrf(submitPageHtml);

        String submitBody = formData(Map.of(
                "sourceCode", SOURCE_CODE,
                "languageId", "62",
                "_csrf", submitCsrf));

        // Bước 3: Bắn đồng thời 100 request tại cùng 1 thời điểm bằng CountDownLatch
        ExecutorService executor = Executors.newFixedThreadPool(TOTAL_REQUESTS);
        CountDownLatch readyLatch = new CountDownLatch(TOTAL_REQUESTS);
        CountDownLatch startLatch = new CountDownLatch(1);

        Map<String, AtomicInteger> statusCounts = new ConcurrentHashMap<>();
        List<Long> latenciesMs = Collections.synchronizedList(new ArrayList<>(TOTAL_REQUESTS));

        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    long t0 = System.nanoTime();
                    HttpResponse<String> res = postForm(
                            client,
                            BASE_URL + "/problem/" + PROBLEM_ID + "/submit",
                            submitBody);
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                    latenciesMs.add(elapsedMs);
                    statusCounts.computeIfAbsent("HTTP " + res.statusCode(), k -> new AtomicInteger())
                            .incrementAndGet();
                } catch (Exception e) {
                    statusCounts.computeIfAbsent("ERROR: " + e.getClass().getSimpleName(), k -> new AtomicInteger())
                            .incrementAndGet();
                }
            });
        }

        readyLatch.await();
        System.out.printf("Đã chuẩn bị %d luồng. Bắt đầu gửi đồng thời...%n", TOTAL_REQUESTS);

        long suiteStart = System.nanoTime();
        startLatch.countDown();

        executor.shutdown();
        boolean finished = executor.awaitTermination(5, TimeUnit.MINUTES);
        long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - suiteStart);

        // Bước 4: In kết quả tổng hợp
        System.out.println("\n================ KẾT QUẢ LOAD TEST ================");
        System.out.printf("Hoàn thành trong timeout: %s%n", finished);
        System.out.printf("Tổng số request:          %d%n", TOTAL_REQUESTS);
        System.out.printf("Tổng thời gian:           %.2f giây%n", totalMs / 1000.0);
        System.out.println("Phân bố kết quả:");
        statusCounts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> System.out.printf("  - %-28s: %d%n", entry.getKey(), entry.getValue().get()));

        if (!latenciesMs.isEmpty()) {
            List<Long> sorted = new ArrayList<>(latenciesMs);
            Collections.sort(sorted);
            double avg = sorted.stream().mapToLong(Long::longValue).average().orElse(0);
            long min = sorted.get(0);
            long max = sorted.get(sorted.size() - 1);
            long p95 = sorted.get((int) Math.min(sorted.size() - 1, Math.ceil(sorted.size() * 0.95) - 1));
            System.out.printf("Latency (ms): min=%d | avg=%.0f | p95=%d | max=%d%n", min, avg, p95, max);
        }
        System.out.println("===================================================");
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postForm(HttpClient client, String url, String formBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractCsrf(String html) {
        Matcher matcher = CSRF_PATTERN.matcher(html);
        if (!matcher.find()) {
            throw new IllegalStateException("Không tìm thấy CSRF token trong HTML trả về.");
        }
        return matcher.group(1);
    }

    private static String formData(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
