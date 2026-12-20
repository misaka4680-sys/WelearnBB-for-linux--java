import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WelearnBrainBurst Java 单文件 GUI 版（Java 17+，仅使用 JDK 标准库）。
 *
 * 编译与运行：
 *   javac -encoding UTF-8 WelearnBrainBurstApp.java
 *   java WelearnBrainBurstApp
 *
 * 特点：
 * - 自带 Swing GUI，单文件即可运行，无需 Maven/Gradle/外部依赖。
 * - 复用 Cookie/Header 导入并尝试持久化到本地文件（Linux/macOS 尽量收紧为 0600）。
 * - 使用 java.net.http.HttpClient 替代 tls-client（JDK 原生 TLS 指纹，不支持自定义 JA3/JA4）。
 * - 遇到 405/429/503 或风控页特征时执行预热与退避重试；遇 401/403/登录页立即熔断。
 * - 默认仅刷时长，带随机抖动；正确率模式默认关闭，开启需二次确认并持续显示红色告警。
 * - 停止或关闭窗口时取消进行中请求与定时任务，不留孤儿线程。
 */
public class WelearnBrainBurstApp {

    private static final DateTimeFormatter LOG_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final List<String> DEFAULT_COURSE_ENDPOINTS = List.of(
            "/api/course/listCourse.json",
            "/ajax/Studyug/getCourseList.aspx"
    );
    private static final List<String> DEFAULT_HEARTBEAT_ENDPOINTS = List.of(
            "/api/study/reportTime.json",
            "/ajax/Studyug/studyTime.aspx"
    );
    private static final List<String> DEFAULT_ACCURACY_ENDPOINTS = List.of(
            "/api/study/submitScore.json",
            "/ajax/Studyug/saveScore.aspx"
    );

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            MainFrame frame = new MainFrame();
            frame.setVisible(true);
        });
    }

    // ==================== 异常与数据模型 ====================

    static class AuthExpiredException extends Exception {
        AuthExpiredException(String message) {
            super(message);
        }
    }

    record CourseItem(String id, String title) {
        @Override
        public String toString() {
            return title + " (" + id + ")";
        }
    }

    record HttpOutcome(int status, String body) {
        boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    // ==================== 工具与脱敏 ====================

    static final class Utils {
        private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
                "(?i)(cookie|set-cookie|authorization|token|password|passwd|pwd)\\s*[:=]\\s*[^\\r\\n;&]+"
        );

        static String redact(String text) {
            if (text == null || text.isEmpty()) return "";
            return SENSITIVE_PATTERN.matcher(text).replaceAll("$1=***");
        }

        static String normalizeCookieHeader(String raw) {
            if (raw == null) return "";
            String trimmed = raw.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                // 轻量提取 JSON 键值 "k":"v"
                Matcher m = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"").matcher(trimmed);
                List<String> pairs = new ArrayList<>();
                while (m.find()) {
                    pairs.add(m.group(1).trim() + "=" + m.group(2).trim());
                }
                return String.join("; ", pairs);
            }
            return trimmed.replaceAll("[\\r\\n]+", " ");
        }

        static boolean looksLikeLoginPage(String html) {
            if (html == null || html.isEmpty()) return false;
            String lower = html.toLowerCase(Locale.ROOT);
            if (lower.contains("courselist") || lower.contains("mycourse")) return false;
            return lower.contains("cas.sflep")
                    || lower.contains("统一身份认证")
                    || lower.contains("账号密码登录")
                    || lower.contains("j_spring_security_check");
        }

        static boolean looksLikeWafChallenge(int status, String body) {
            if (status == 405 || status == 429 || status == 503) return true;
            if (body == null) return false;
            String head = body.substring(0, Math.min(body.length(), 600)).toLowerCase(Locale.ROOT);
            return head.contains("acw_sc") || head.contains("aliyundun") || head.contains("waf challenge");
        }

        static long computeJitterMillis(int intervalSec, int jitterSec) {
            long baseMs = Math.max(10, intervalSec) * 1000L;
            long jitterMs = Math.max(0, jitterSec) * 1000L;
            double delta = (ThreadLocalRandom.current().nextDouble() * 2.0 - 1.0) * jitterMs;
            return Math.max(8_000L, Math.round(baseMs + delta));
        }

        static Path defaultDataDir() {
            String home = System.getProperty("user.home", ".");
            return Paths.get(home, ".local", "share", "welearn-brainburst-java");
        }

        static void setOwnerOnlyPermissions(Path file) {
            try {
                Set<PosixFilePermission> perms = EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE
                );
                Files.setPosixFilePermissions(file, perms);
            } catch (Exception ignored) {
                // Windows 或不支持 POSIX 权限的文件系统忽略
            }
        }
    }

    // ==================== 网络与 WAF 传输层 ====================

    static final class WafHttpClient {
        private final HttpClient client;
        private volatile String baseUrl = "https://welearn.sflep.com";
        private volatile String cookieHeader = "";
        private volatile int maxRetries = 3;

        WafHttpClient() {
            CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            this.client = HttpClient.newBuilder()
                    .cookieHandler(cookieManager)
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(12))
                    .build();
        }

        void configure(String baseUrl, String cookieHeader, int maxRetries) {
            this.baseUrl = baseUrl.replaceAll("/+$", "");
            this.cookieHeader = Utils.normalizeCookieHeader(cookieHeader);
            this.maxRetries = Math.max(0, maxRetries);
        }

        String getCookieHeader() {
            return cookieHeader;
        }

        boolean hasCookie() {
            return cookieHeader != null && !cookieHeader.isBlank();
        }

        HttpOutcome rawRequest(String method, String path, String jsonBody, CompletableFuture<Void> cancelSignal)
                throws IOException, InterruptedException, AuthExpiredException {
            if (cancelSignal.isDone()) {
                throw new InterruptedException("任务已取消");
            }
            URI uri = path.startsWith("http") ? URI.create(path) : URI.create(baseUrl + path);
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Referer", baseUrl + "/student/index.html")
                    .header("X-Requested-With", "XMLHttpRequest");

            if (hasCookie()) {
                builder.header("Cookie", cookieHeader);
            }

            if ("POST".equalsIgnoreCase(method)) {
                String body = jsonBody == null ? "{}" : jsonBody;
                builder.header("Content-Type", "application/json;charset=UTF-8");
                builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }

            HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = resp.statusCode();
            String body = resp.body() == null ? "" : resp.body();

            if (status == 401 || status == 403 || Utils.looksLikeLoginPage(body)) {
                throw new AuthExpiredException("登录态无效或已过期 (HTTP " + status + ")");
            }
            return new HttpOutcome(status, body);
        }

        void warmup(CompletableFuture<Void> cancelSignal) throws IOException, InterruptedException, AuthExpiredException {
            rawRequest("GET", "/student/index.html", null, cancelSignal);
        }

        HttpOutcome requestWithWafRetry(
                String method,
                String path,
                String jsonBody,
                CompletableFuture<Void> cancelSignal,
                java.util.function.Consumer<String> logger
        ) throws IOException, InterruptedException, AuthExpiredException {
            int attempt = 0;
            HttpOutcome last = new HttpOutcome(0, "");

            while (attempt <= maxRetries) {
                if (cancelSignal.isDone()) {
                    throw new InterruptedException("任务已取消");
                }
                last = rawRequest(method, path, jsonBody, cancelSignal);
                if (Utils.looksLikeWafChallenge(last.status(), last.body()) && attempt < maxRetries) {
                    attempt++;
                    long backoffMs = 1200L * attempt + ThreadLocalRandom.current().nextInt(600);
                    logger.accept(String.format("命中 WAF/状态 %d (%s)，预热后 %d ms 重试 (%d/%d)",
                            last.status(), path, backoffMs, attempt, maxRetries));
                    warmup(cancelSignal);
                    sleepInterruptibly(backoffMs, cancelSignal);
                    continue;
                }
                return last;
            }
            return last;
        }

        static void sleepInterruptibly(long millis, CompletableFuture<Void> cancelSignal) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < deadline) {
                if (cancelSignal.isDone()) {
                    throw new InterruptedException("任务已取消");
                }
                long slice = Math.min(250L, deadline - System.currentTimeMillis());
                if (slice > 0) {
                    Thread.sleep(slice);
                }
            }
        }
    }

    // ==================== 主窗口与任务控制器 ====================

    static final class MainFrame extends JFrame {
        private final WafHttpClient httpClient = new WafHttpClient();
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "wbb-java-worker");
            t.setDaemon(true);
            return t;
        });

        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicInteger cycleCounter = new AtomicInteger(0);
        private volatile CompletableFuture<Void> activeCancelSignal = new CompletableFuture<>();
        private volatile ScheduledFuture<?> scheduledTask;

        private final JTextField baseUrlField = new JTextField("https://welearn.sflep.com");
        private final JTextArea cookieArea = new JTextArea(2, 40);
        private final JTextField intervalField = new JTextField("45", 6);
        private final JTextField jitterField = new JTextField("12", 6);
        private final JTextField retriesField = new JTextField("3", 4);
        private final JCheckBox accuracyCheck = new JCheckBox("启用正确率模式（默认关闭，高审计风险）", false);
        private final JComboBox<CourseItem> courseCombo = new JComboBox<>();

        private final JLabel statusLabel = new JLabel("状态：未登录 / 就绪");
        private final JLabel warningBanner = new JLabel(
                "⚠️ 风险提示：正确率模式已开启！直刷成绩易被教师/平台审计清空，建议保持关闭。",
                SwingConstants.CENTER
        );
        private final JTextArea logArea = new JTextArea();

        private final JButton startBtn = new JButton("开始刷时长");
        private final JButton stopBtn = new JButton("停止");
        private final JButton refreshBtn = new JButton("刷新课程");
        private final JButton checkBtn = new JButton("校验登录态");
        private final JButton saveCookieBtn = new JButton("保存 Cookie (0600)");

        MainFrame() {
            super("WelearnBrainBurst · Java 单文件 GUI");
            setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            setSize(820, 600);
            setLocationRelativeTo(null);

            initUi();
            loadSavedCookieIfExists();
            bindEvents();
        }

        private void initUi() {
            JPanel root = new JPanel(new BorderLayout(8, 8));
            root.setBorder(new EmptyBorder(10, 10, 10, 10));

            // 顶部风险横幅（默认隐藏）
            warningBanner.setOpaque(true);
            warningBanner.setBackground(new Color(0xFE, 0xE2, 0xE2));
            warningBanner.setForeground(new Color(0x99, 0x1B, 0x1B));
            warningBanner.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(0xDC, 0x26, 0x26)),
                    new EmptyBorder(6, 10, 6, 10)
            ));
            warningBanner.setVisible(false);
            root.add(warningBanner, BorderLayout.NORTH);

            // 中部配置与控制区
            JPanel topPanel = new JPanel();
            topPanel.setLayout(new BoxLayout(topPanel, BoxLayout.Y_AXIS));

            JPanel urlRow = new JPanel(new BorderLayout(6, 0));
            urlRow.add(new JLabel("站点地址："), BorderLayout.WEST);
            urlRow.add(baseUrlField, BorderLayout.CENTER);
            topPanel.add(urlRow);
            topPanel.add(Box.createVerticalStrut(6));

            JPanel cookieRow = new JPanel(new BorderLayout(6, 0));
            cookieRow.add(new JLabel("Cookie："), BorderLayout.WEST);
            cookieArea.setLineWrap(true);
            cookieRow.add(new JScrollPane(cookieArea), BorderLayout.CENTER);
            topPanel.add(cookieRow);
            topPanel.add(Box.createVerticalStrut(6));

            JPanel cfgRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            cfgRow.add(new JLabel("间隔(秒):"));
            cfgRow.add(intervalField);
            cfgRow.add(new JLabel("抖动(秒):"));
            cfgRow.add(jitterField);
            cfgRow.add(new JLabel("WAF重试:"));
            cfgRow.add(retriesField);
            cfgRow.add(accuracyCheck);
            topPanel.add(cfgRow);

            JPanel courseRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            courseRow.add(new JLabel("课程:"));
            courseCombo.setPreferredSize(new Dimension(320, 26));
            courseRow.add(courseCombo);
            courseRow.add(refreshBtn);
            courseRow.add(checkBtn);
            courseRow.add(saveCookieBtn);
            topPanel.add(courseRow);

            JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
            startBtn.setBackground(new Color(0x0F, 0x76, 0x6E));
            startBtn.setForeground(Color.WHITE);
            stopBtn.setBackground(new Color(0xB9, 0x1C, 0x1C));
            stopBtn.setForeground(Color.WHITE);
            stopBtn.setEnabled(false);
            actionRow.add(startBtn);
            actionRow.add(stopBtn);
            actionRow.add(statusLabel);
            topPanel.add(actionRow);

            root.add(topPanel, BorderLayout.CENTER);

            // 底部日志区
            logArea.setEditable(false);
            logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            JScrollPane logScroll = new JScrollPane(logArea);
            logScroll.setPreferredSize(new Dimension(780, 260));
            root.add(logScroll, BorderLayout.SOUTH);

            setContentPane(root);
        }

        private void bindEvents() {
            accuracyCheck.addActionListener(e -> {
                if (accuracyCheck.isSelected()) {
                    int ans = JOptionPane.showConfirmDialog(
                            this,
                            "正确率模式存在较高审计清空风险，确定要开启吗？",
                            "风险二次确认",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.WARNING_MESSAGE
                    );
                    if (ans != JOptionPane.YES_OPTION) {
                        accuracyCheck.setSelected(false);
                    }
                }
                warningBanner.setVisible(accuracyCheck.isSelected());
                appendLog(accuracyCheck.isSelected()
                        ? "已开启正确率模式（高审计风险）"
                        : "已关闭正确率模式");
            });

            saveCookieBtn.addActionListener(e -> saveCookieToDisk());
            checkBtn.addActionListener(e -> runOnceAsync(this::checkSessionAction));
            refreshBtn.addActionListener(e -> runOnceAsync(this::refreshCoursesAction));
            startBtn.addActionListener(e -> startLoop());
            stopBtn.addActionListener(e -> stopLoop("已手动停止", false));

            addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent e) {
                    stopLoop("窗口关闭，清理任务", false);
                    scheduler.shutdownNow();
                    dispose();
                }
            });
        }

        private Path cookiePath() {
            return Utils.defaultDataDir().resolve("cookies.txt");
        }

        private void loadSavedCookieIfExists() {
            Path p = cookiePath();
            if (Files.exists(p)) {
                try {
                    String content = Files.readString(p, StandardCharsets.UTF_8).trim();
                    cookieArea.setText(content);
                    appendLog("已加载本地 Cookie 文件（内容已脱敏）");
                } catch (IOException ex) {
                    appendLog("读取 Cookie 文件失败: " + ex.getMessage());
                }
            }
        }

        private void saveCookieToDisk() {
            try {
                Path dir = Utils.defaultDataDir();
                Files.createDirectories(dir);
                Path p = cookiePath();
                String normalized = Utils.normalizeCookieHeader(cookieArea.getText());
                Files.writeString(p, normalized, StandardCharsets.UTF_8);
                Utils.setOwnerOnlyPermissions(p);
                syncClientConfig();
                appendLog("Cookie 已保存并尝试设为 0600 权限");
            } catch (IOException ex) {
                appendLog("保存 Cookie 失败: " + ex.getMessage());
            }
        }

        private void syncClientConfig() {
            int retries = parseIntSafe(retriesField.getText(), 3, 0, 10);
            httpClient.configure(baseUrlField.getText(), cookieArea.getText(), retries);
        }

        private void runOnceAsync(ThrowingAction action) {
            syncClientConfig();
            CompletableFuture<Void> signal = new CompletableFuture<>();
            scheduler.submit(() -> {
                try {
                    action.run(signal);
                } catch (AuthExpiredException ex) {
                    setStatus("未登录或 Cookie 已过期", true);
                    appendLog("登录态失效，已停止重试: " + ex.getMessage());
                } catch (Exception ex) {
                    appendLog("操作失败: " + ex.getMessage());
                }
            });
        }

        private void checkSessionAction(CompletableFuture<Void> signal) throws Exception {
            if (!httpClient.hasCookie()) {
                setStatus("未登录（缺少 Cookie）", true);
                appendLog("未检测到 Cookie，请先粘贴并保存 Cookie");
                return;
            }
            setStatus("正在校验登录态...", false);
            httpClient.warmup(signal);
            setStatus("登录态有效", false);
            appendLog("登录态校验通过");
        }

        private void refreshCoursesAction(CompletableFuture<Void> signal) throws Exception {
            if (!httpClient.hasCookie()) {
                setStatus("未登录（缺少 Cookie）", true);
                appendLog("未登录，跳过课程拉取");
                return;
            }
            List<CourseItem> found = new ArrayList<>();
            for (String ep : DEFAULT_COURSE_ENDPOINTS) {
                if (signal.isDone()) return;
                HttpOutcome out = httpClient.requestWithWafRetry("GET", ep, null, signal, this::appendLog);
                if (out.is2xx() && out.body().contains("course")) {
                    found.add(new CourseItem("api-course", "接口课程 (" + ep + ")"));
                    break;
                }
            }
            if (found.isEmpty()) {
                found.add(new CourseItem("current-course", "当前页面课程（降级占位）"));
            }
            SwingUtilities.invokeLater(() -> {
                courseCombo.removeAllItems();
                for (CourseItem item : found) {
                    courseCombo.addItem(item);
                }
            });
            appendLog("课程列表已更新，共 " + found.size() + " 项");
        }

        private void startLoop() {
            if (!running.compareAndSet(false, true)) return;
            syncClientConfig();
            if (!httpClient.hasCookie()) {
                running.set(false);
                setStatus("未登录或 Cookie 为空", true);
                appendLog("未登录，拒绝启动循环");
                return;
            }

            activeCancelSignal = new CompletableFuture<>();
            startBtn.setEnabled(false);
            stopBtn.setEnabled(true);
            setStatus("运行中...", false);
            appendLog("启动刷时长循环（随机抖动防固定节奏）");

            scheduleNextTick(0L, activeCancelSignal);
        }

        private void scheduleNextTick(long delayMs, CompletableFuture<Void> signal) {
            if (!running.get() || signal.isDone()) return;
            scheduledTask = scheduler.schedule(() -> {
                if (!running.get() || signal.isDone()) return;
                try {
                    CourseItem selected = (CourseItem) courseCombo.getSelectedItem();
                    String courseId = selected != null ? selected.id() : "current-course";
                    int intervalSec = parseIntSafe(intervalField.getText(), 45, 10, 600);
                    int jitterSec = parseIntSafe(jitterField.getText(), 12, 0, 120);

                    String payload = String.format(Locale.ROOT,
                            "{\"courseId\":\"%s\",\"durationSec\":%d,\"ts\":%d}",
                            escapeJson(courseId), intervalSec, System.currentTimeMillis() / 1000L);

                    boolean ok = false;
                    for (String ep : DEFAULT_HEARTBEAT_ENDPOINTS) {
                        HttpOutcome out = httpClient.requestWithWafRetry("POST", ep, payload, signal, this::appendLog);
                        if (out.is2xx()) {
                            ok = true;
                            break;
                        }
                    }

                    int count = cycleCounter.incrementAndGet();
                    if (ok) {
                        setStatus("运行中 · 第 " + count + " 次上报成功", false);
                        appendLog("心跳上报成功 [" + courseId + "]");
                    } else {
                        setStatus("上报未命中（请核对接口）", true);
                        appendLog("心跳端点未返回 2xx [" + courseId + "]");
                    }

                    if (accuracyCheck.isSelected()) {
                        String accPayload = String.format(Locale.ROOT,
                                "{\"courseId\":\"%s\",\"accuracy\":85}", escapeJson(courseId));
                        for (String ep : DEFAULT_ACCURACY_ENDPOINTS) {
                            HttpOutcome out = httpClient.requestWithWafRetry("POST", ep, accPayload, signal, this::appendLog);
                            if (out.is2xx()) {
                                appendLog("正确率上报已发送（高审计风险）");
                                break;
                            }
                        }
                    }

                    long nextDelay = Utils.computeJitterMillis(intervalSec, jitterSec);
                    appendLog(String.format(Locale.ROOT, "等待 %.1f 秒后执行下一次心跳...", nextDelay / 1000.0));
                    scheduleNextTick(nextDelay, signal);
                } catch (AuthExpiredException ex) {
                    stopLoop("未登录或 Cookie 已过期，已熔断停止", true);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (Exception ex) {
                    appendLog("循环异常: " + ex.getMessage());
                    stopLoop("异常已停止", true);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }

        private void stopLoop(String reason, boolean isError) {
            running.set(false);
            CompletableFuture<Void> sig = activeCancelSignal;
            if (sig != null && !sig.isDone()) {
                sig.cancel(true);
            }
            ScheduledFuture<?> task = scheduledTask;
            if (task != null) {
                task.cancel(false);
            }
            SwingUtilities.invokeLater(() -> {
                startBtn.setEnabled(true);
                stopBtn.setEnabled(false);
                setStatus(reason, isError);
            });
            appendLog(reason);
        }

        private void setStatus(String text, boolean isError) {
            SwingUtilities.invokeLater(() -> {
                statusLabel.setText("状态：" + text);
                statusLabel.setForeground(isError ? new Color(0xB9, 0x1C, 0x1C) : new Color(0x0F, 0x76, 0x6E));
            });
        }

        private void appendLog(String msg) {
            String line = "[" + LocalDateTime.now().format(LOG_FMT) + "] " + Utils.redact(msg) + "\n";
            SwingUtilities.invokeLater(() -> {
                logArea.append(line);
                logArea.setCaretPosition(logArea.getDocument().getLength());
            });
        }

        private static int parseIntSafe(String raw, int def, int min, int max) {
            try {
                int v = Integer.parseInt(raw.trim());
                return Math.max(min, Math.min(max, v));
            } catch (Exception e) {
                return def;
            }
        }

        private static String escapeJson(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }

        @FunctionalInterface
        interface ThrowingAction {
            void run(CompletableFuture<Void> cancelSignal) throws Exception;
        }
    }
}
