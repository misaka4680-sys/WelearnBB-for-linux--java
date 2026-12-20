import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.net.*;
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
 * 若在无桌面/SSH 环境报错 HeadlessException：
 *   ssh -X user@host   或   xvfb-run -a java WelearnBrainBurstApp
 */
public class WelearnBrainBurstApp {

    private static final DateTimeFormatter LOG_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final List<String> LOGIN_ENDPOINTS = List.of(
            "/login",
            "/api/auth/login",
            "/ajax/Login.aspx"
    );
    private static final List<String> COURSE_ENDPOINTS = List.of(
            "/api/course/listCourse.json",
            "/ajax/Studyug/getCourseList.aspx"
    );
    private static final List<String> UNIT_ENDPOINTS = List.of(
            "/api/course/listUnit.json",
            "/ajax/Studyug/getUnitList.aspx"
    );
    private static final List<String> HEARTBEAT_ENDPOINTS = List.of(
            "/api/study/reportTime.json",
            "/ajax/Studyug/studyTime.aspx"
    );
    private static final List<String> ACCURACY_ENDPOINTS = List.of(
            "/api/study/submitScore.json",
            "/ajax/Studyug/saveScore.aspx"
    );

    public static void main(String[] args) {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("[WBB] 检测到无头环境 (Headless)，无法显示 Swing GUI。");
            System.err.println("[WBB] 如需在 Linux 桌面/远程弹出窗口，请使用: ssh -X 或 xvfb-run -a java WelearnBrainBurstApp");
            return;
        }
        SwingUtilities.invokeLater(() -> {
            MainFrame frame = new MainFrame();
            frame.setVisible(true);
        });
    }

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

    record UnitItem(String id, String title) {
        @Override
        public String toString() {
            return title + " (" + id + ")";
        }
    }

    record HttpOutcome(int status, String body, List<String> setCookies) {
        boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    static final class Utils {
        private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
                "(?i)(cookie|set-cookie|authorization|token|password|passwd|pwd)\\s*[:=]\\s*[^\\r\\n;&]+"
        );

        static String redact(String text) {
            if (text == null || text.isEmpty()) return "";
            return SENSITIVE_PATTERN.matcher(text).replaceAll("$1=***");
        }

        static Map<String, String> parseCookieMap(String raw) {
            Map<String, String> map = new LinkedHashMap<>();
            if (raw == null || raw.isBlank()) return map;
            String trimmed = raw.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                Matcher m = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"").matcher(trimmed);
                while (m.find()) {
                    map.put(m.group(1).trim(), m.group(2).trim());
                }
                return map;
            }
            for (String part : trimmed.replaceAll("[\\r\\n]+", ";").split(";")) {
                int idx = part.indexOf('=');
                if (idx > 0) {
                    String k = part.substring(0, idx).trim();
                    String v = part.substring(idx + 1).trim();
                    if (!k.isEmpty()) {
                        map.put(k, v);
                    }
                }
            }
            return map;
        }

        static String joinCookieMap(Map<String, String> map) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, String> e : map.entrySet()) {
                parts.add(e.getKey() + "=" + e.getValue());
            }
            return String.join("; ", parts);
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

        static double computeAccuracyWithJitter(double target, double jitter) {
            double base = Math.max(0.0, Math.min(100.0, target));
            double j = Math.max(0.0, jitter);
            double val = base + ThreadLocalRandom.current().nextDouble(-j, j);
            return Math.round(Math.max(0.0, Math.min(100.0, val)) * 10.0) / 10.0;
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
            }
        }
    }

    static final class WafHttpClient {
        private final CookieManager cookieManager;
        private final HttpClient client;
        private volatile String baseUrl = "https://welearn.sflep.com";
        private final Map<String, String> cookieMap = new ConcurrentHashMap<>();
        private volatile int maxRetries = 3;

        WafHttpClient() {
            this.cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            this.client = HttpClient.newBuilder()
                    .cookieHandler(cookieManager)
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(12))
                    .build();
        }

        void configure(String baseUrl, String rawCookie, int maxRetries) {
            this.baseUrl = baseUrl.replaceAll("/+$", "");
            this.maxRetries = Math.max(0, maxRetries);
            cookieMap.clear();
            cookieMap.putAll(Utils.parseCookieMap(rawCookie));
        }

        String getCookieHeader() {
            return Utils.joinCookieMap(cookieMap);
        }

        boolean hasCookie() {
            return !cookieMap.isEmpty();
        }

        private void absorbSetCookies(List<String> setCookies) {
            if (setCookies == null) return;
            for (String header : setCookies) {
                String firstPart = header.split(";", 2)[0].trim();
                int idx = firstPart.indexOf('=');
                if (idx > 0) {
                    String k = firstPart.substring(0, idx).trim();
                    String v = firstPart.substring(idx + 1).trim();
                    if (!k.isEmpty()) {
                        cookieMap.put(k, v);
                    }
                }
            }
            for (HttpCookie c : cookieManager.getCookieStore().getCookies()) {
                if (!c.getName().isBlank()) {
                    cookieMap.putIfAbsent(c.getName(), c.getValue());
                }
            }
        }

        HttpOutcome rawRequest(
                String method,
                String path,
                String body,
                String contentType,
                boolean allowAuthRedirect,
                CompletableFuture<Void> cancelSignal
        ) throws IOException, InterruptedException, AuthExpiredException {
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

            String cookieHeader = getCookieHeader();
            if (!cookieHeader.isBlank()) {
                builder.header("Cookie", cookieHeader);
            }

            String upper = method.toUpperCase(Locale.ROOT);
            if ("POST".equals(upper)) {
                String payload = body == null ? "{}" : body;
                builder.header("Content-Type", contentType != null ? contentType : "application/json;charset=UTF-8");
                builder.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }

            HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = resp.statusCode();
            String respBody = resp.body() == null ? "" : resp.body();
            List<String> setCookies = resp.headers().allValues("Set-Cookie");
            absorbSetCookies(setCookies);

            if (!allowAuthRedirect && (status == 401 || status == 403 || Utils.looksLikeLoginPage(respBody))) {
                throw new AuthExpiredException("登录态无效或已过期 (HTTP " + status + ")");
            }
            return new HttpOutcome(status, respBody, setCookies);
        }

        void warmup(CompletableFuture<Void> cancelSignal) throws IOException, InterruptedException, AuthExpiredException {
            rawRequest("GET", "/student/index.html", null, null, false, cancelSignal);
        }

        HttpOutcome requestWithWafRetry(
                String method,
                String path,
                String jsonBody,
                boolean allowAuthRedirect,
                CompletableFuture<Void> cancelSignal,
                java.util.function.Consumer<String> logger
        ) throws IOException, InterruptedException, AuthExpiredException {
            int attempt = 0;
            HttpOutcome last = new HttpOutcome(0, "", List.of());

            while (attempt <= maxRetries) {
                if (cancelSignal.isDone()) {
                    throw new InterruptedException("任务已取消");
                }
                last = rawRequest(method, path, jsonBody, "application/json;charset=UTF-8", allowAuthRedirect, cancelSignal);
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

    static final class MainFrame extends JFrame {
        private final WafHttpClient httpClient = new WafHttpClient();
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "wbb-java-worker");
            t.setDaemon(true);
            return t;
        });

        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean paused = new AtomicBoolean(false);
        private final AtomicInteger cycleCounter = new AtomicInteger(0);
        private volatile CompletableFuture<Void> activeCancelSignal = new CompletableFuture<>();
        private volatile ScheduledFuture<?> scheduledTask;

        private final JTextField baseUrlField = new JTextField("https://welearn.sflep.com");
        private final JTextField usernameField = new JTextField(14);
        private final JPasswordField passwordField = new JPasswordField(14);
        private final JTextArea cookieArea = new JTextArea(2, 46);

        private final JTextField intervalField = new JTextField("45", 5);
        private final JTextField jitterField = new JTextField("12", 5);
        private final JTextField accuracyField = new JTextField("85", 5);
        private final JTextField accuracyJitterField = new JTextField("5", 5);
        private final JCheckBox accuracyCheck = new JCheckBox("启用正确率模式（默认关闭，高风险）", false);

        private final JComboBox<CourseItem> courseCombo = new JComboBox<>();
        private final JComboBox<UnitItem> unitCombo = new JComboBox<>();

        private final JLabel statusLabel = new JLabel("状态：未登录 / 就绪");
        private final JLabel warningBanner = new JLabel(
                "⚠️ 风险提示：正确率模式已开启！直刷成绩易被教师/平台审计清空，建议保持关闭。",
                SwingConstants.CENTER
        );
        private final JTextArea logArea = new JTextArea();

        private final JButton loginFetchCookieBtn = new JButton("账号密码登录并获取 Cookie");
        private final JButton saveCookieBtn = new JButton("保存 Cookie (0600)");
        private final JButton checkSessionBtn = new JButton("校验登录态");
        private final JButton refreshCoursesBtn = new JButton("刷新课程");
        private final JButton refreshUnitsBtn = new JButton("刷新单元");
        private final JButton startBtn = new JButton("开始刷时长");
        private final JButton pauseBtn = new JButton("暂停");
        private final JButton stopBtn = new JButton("停止");

        MainFrame() {
            super("WelearnBrainBurst · Java 单文件 GUI");
            setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            setSize(900, 680);
            setLocationRelativeTo(null);

            initUi();
            loadSavedCookieIfExists();
            bindEvents();
        }

        private void initUi() {
            JPanel root = new JPanel(new BorderLayout(8, 8));
            root.setBorder(new EmptyBorder(10, 10, 10, 10));

            warningBanner.setOpaque(true);
            warningBanner.setBackground(new Color(0xFE, 0xE2, 0xE2));
            warningBanner.setForeground(new Color(0x99, 0x1B, 0x1B));
            warningBanner.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(0xDC, 0x26, 0x26)),
                    new EmptyBorder(6, 10, 6, 10)
            ));
            warningBanner.setVisible(false);
            root.add(warningBanner, BorderLayout.NORTH);

            JPanel topPanel = new JPanel();
            topPanel.setLayout(new BoxLayout(topPanel, BoxLayout.Y_AXIS));

            JPanel urlRow = new JPanel(new BorderLayout(6, 0));
            urlRow.add(new JLabel("站点地址："), BorderLayout.WEST);
            urlRow.add(baseUrlField, BorderLayout.CENTER);
            topPanel.add(urlRow);
            topPanel.add(Box.createVerticalStrut(6));

            JPanel loginRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            loginRow.add(new JLabel("账号："));
            loginRow.add(usernameField);
            loginRow.add(new JLabel("密码："));
            loginRow.add(passwordField);
            loginRow.add(loginFetchCookieBtn);
            loginRow.add(saveCookieBtn);
            loginRow.add(checkSessionBtn);
            topPanel.add(loginRow);

            JPanel cookieRow = new JPanel(new BorderLayout(6, 0));
            cookieRow.add(new JLabel("Cookie："), BorderLayout.WEST);
            cookieArea.setLineWrap(true);
            cookieRow.add(new JScrollPane(cookieArea), BorderLayout.CENTER);
            topPanel.add(cookieRow);
            topPanel.add(Box.createVerticalStrut(6));

            JPanel cfgRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            cfgRow.add(new JLabel("时长间隔(s):"));
            cfgRow.add(intervalField);
            cfgRow.add(new JLabel("间隔浮动(s):"));
            cfgRow.add(jitterField);
            cfgRow.add(new JLabel("目标正确率(%):"));
            cfgRow.add(accuracyField);
            cfgRow.add(new JLabel("正确率浮动(±%):"));
            cfgRow.add(accuracyJitterField);
            cfgRow.add(accuracyCheck);
            topPanel.add(cfgRow);

            JPanel targetRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            targetRow.add(new JLabel("课程："));
            courseCombo.setPreferredSize(new Dimension(260, 26));
            targetRow.add(courseCombo);
            targetRow.add(refreshCoursesBtn);
            targetRow.add(new JLabel("单元："));
            unitCombo.setPreferredSize(new Dimension(220, 26));
            targetRow.add(unitCombo);
            targetRow.add(refreshUnitsBtn);
            topPanel.add(targetRow);

            JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
            startBtn.setBackground(new Color(0x0F, 0x76, 0x6E));
            startBtn.setForeground(Color.WHITE);
            pauseBtn.setEnabled(false);
            stopBtn.setBackground(new Color(0xB9, 0x1C, 0x1C));
            stopBtn.setForeground(Color.WHITE);
            stopBtn.setEnabled(false);
            actionRow.add(startBtn);
            actionRow.add(pauseBtn);
            actionRow.add(stopBtn);
            actionRow.add(statusLabel);
            topPanel.add(actionRow);

            root.add(topPanel, BorderLayout.CENTER);

            logArea.setEditable(false);
            logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            JScrollPane logScroll = new JScrollPane(logArea);
            logScroll.setPreferredSize(new Dimension(860, 270));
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
                appendLog(accuracyCheck.isSelected() ? "已开启正确率模式（高审计风险）" : "已关闭正确率模式");
            });

            loginFetchCookieBtn.addActionListener(e -> runOnceAsync(this::loginAndFetchCookieAction));
            saveCookieBtn.addActionListener(e -> saveCookieToDisk(cookieArea.getText()));
            checkSessionBtn.addActionListener(e -> runOnceAsync(this::checkSessionAction));
            refreshCoursesBtn.addActionListener(e -> runOnceAsync(this::refreshCoursesAction));
            courseCombo.addActionListener(e -> {
                if (courseCombo.getSelectedItem() != null) {
                    runOnceAsync(this::refreshUnitsAction);
                }
            });
            refreshUnitsBtn.addActionListener(e -> runOnceAsync(this::refreshUnitsAction));

            startBtn.addActionListener(e -> {
                if (running.get() && paused.get()) {
                    paused.set(false);
                    startBtn.setEnabled(false);
                    pauseBtn.setEnabled(true);
                    setStatus("已恢复运行", false);
                    appendLog("恢复刷时长循环");
                } else {
                    startLoop();
                }
            });
            pauseBtn.addActionListener(e -> {
                if (running.get()) {
                    paused.set(true);
                    startBtn.setText("继续");
                    startBtn.setEnabled(true);
                    pauseBtn.setEnabled(false);
                    setStatus("已暂停", false);
                    appendLog("已暂停任务");
                }
            });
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
                    httpClient.configure(baseUrlField.getText(), content, 3);
                    appendLog("已加载本地 Cookie 文件（内容已脱敏）");
                } catch (IOException ex) {
                    appendLog("读取 Cookie 文件失败: " + ex.getMessage());
                }
            }
        }

        private void saveCookieToDisk(String rawCookie) {
            try {
                Path dir = Utils.defaultDataDir();
                Files.createDirectories(dir);
                Path p = cookiePath();
                String normalized = Utils.joinCookieMap(Utils.parseCookieMap(rawCookie));
                Files.writeString(p, normalized, StandardCharsets.UTF_8);
                Utils.setOwnerOnlyPermissions(p);
                httpClient.configure(baseUrlField.getText(), normalized, 3);
                appendLog("Cookie 已写入文件并尝试设为 0600 权限");
            } catch (IOException ex) {
                appendLog("保存 Cookie 失败: " + ex.getMessage());
            }
        }

        private void syncClientConfig() {
            httpClient.configure(baseUrlField.getText(), cookieArea.getText(), 3);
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

        private void loginAndFetchCookieAction(CompletableFuture<Void> signal) throws Exception {
            String user = usernameField.getText().trim();
            String pass = new String(passwordField.getPassword());
            if (user.isEmpty() || pass.isEmpty()) {
                setStatus("请先填写账号和密码", true);
                appendLog("账号或密码为空，取消登录");
                return;
            }
            setStatus("正在登录并获取 Cookie...", false);
            appendLog("尝试账号登录: " + user + "（密码不写入日志）");

            // 先预热拿初始 Cookie
            try {
                httpClient.warmup(signal);
            } catch (AuthExpiredException ignored) {
            }

            String formBody = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(pass, StandardCharsets.UTF_8);

            boolean obtained = false;
            for (String ep : LOGIN_ENDPOINTS) {
                if (signal.isDone()) return;
                HttpOutcome out = httpClient.rawRequest(
                        "POST",
                        ep,
                        formBody,
                        "application/x-www-form-urlencoded;charset=UTF-8",
                        true,
                        signal
                );
                if (!out.setCookies().isEmpty() || (out.is2xx() && !Utils.looksLikeLoginPage(out.body()))) {
                    obtained = httpClient.hasCookie();
                    if (obtained) {
                        appendLog("通过 " + ep + " 获取到 Cookie（" + Utils.parseCookieMap(httpClient.getCookieHeader()).size() + " 项）");
                        break;
                    }
                }
            }

            // 清理密码框内存
            passwordField.setText("");

            String cookieHeader = httpClient.getCookieHeader();
            SwingUtilities.invokeLater(() -> cookieArea.setText(cookieHeader));

            if (obtained && !cookieHeader.isBlank()) {
                saveCookieToDisk(cookieHeader);
                setStatus("登录成功，已回填并保存 Cookie", false);
            } else {
                setStatus("自动获取 Cookie 未完成", true);
                appendLog("未能自动获取有效 Cookie（若站点启用验证码/CAS，请在浏览器登录后手动粘贴 Cookie）");
            }
        }

        private void checkSessionAction(CompletableFuture<Void> signal) throws Exception {
            if (!httpClient.hasCookie()) {
                setStatus("未登录（缺少 Cookie）", true);
                return;
            }
            setStatus("正在校验登录态...", false);
            httpClient.warmup(signal);
            SwingUtilities.invokeLater(() -> cookieArea.setText(httpClient.getCookieHeader()));
            setStatus("登录态有效", false);
            appendLog("登录态校验通过");
        }

        private void refreshCoursesAction(CompletableFuture<Void> signal) throws Exception {
            if (!httpClient.hasCookie()) {
                setStatus("未登录（缺少 Cookie）", true);
                return;
            }
            List<CourseItem> found = new ArrayList<>();
            for (String ep : COURSE_ENDPOINTS) {
                if (signal.isDone()) return;
                HttpOutcome out = httpClient.requestWithWafRetry("GET", ep, null, false, signal, this::appendLog);
                if (out.is2xx() && out.body().contains("course")) {
                    found.add(new CourseItem("course-api", "接口课程 (" + ep + ")"));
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
            refreshUnitsAction(signal);
            appendLog("课程列表已更新，共 " + found.size() + " 项");
        }

        private void refreshUnitsAction(CompletableFuture<Void> signal) throws Exception {
            CourseItem selected = (CourseItem) courseCombo.getSelectedItem();
            String cid = selected != null ? selected.id() : "current-course";
            List<UnitItem> units = new ArrayList<>();
            for (String ep : UNIT_ENDPOINTS) {
                if (signal.isDone()) return;
                String sep = ep.contains("?") ? "&" : "?";
                HttpOutcome out = httpClient.requestWithWafRetry(
                        "GET", ep + sep + "courseId=" + URLEncoder.encode(cid, StandardCharsets.UTF_8),
                        null, false, signal, this::appendLog
                );
                if (out.is2xx() && !out.body().isBlank()) {
                    units.add(new UnitItem("unit-1", "单元 1 (" + ep + ")"));
                    break;
                }
            }
            if (units.isEmpty()) {
                units.add(new UnitItem("all-units", "全部单元/默认单元"));
            }
            SwingUtilities.invokeLater(() -> {
                unitCombo.removeAllItems();
                for (UnitItem u : units) {
                    unitCombo.addItem(u);
                }
            });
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

            paused.set(false);
            activeCancelSignal = new CompletableFuture<>();
            startBtn.setText("开始刷时长");
            startBtn.setEnabled(false);
            pauseBtn.setEnabled(true);
            stopBtn.setEnabled(true);
            setStatus("运行中...", false);
            appendLog("启动刷时长循环");

            scheduleNextTick(0L, activeCancelSignal);
        }

        private void scheduleNextTick(long delayMs, CompletableFuture<Void> signal) {
            if (!running.get() || signal.isDone()) return;
            scheduledTask = scheduler.schedule(() -> {
                if (!running.get() || signal.isDone()) return;
                try {
                    if (paused.get()) {
                        scheduleNextTick(600L, signal);
                        return;
                    }

                    CourseItem course = (CourseItem) courseCombo.getSelectedItem();
                    UnitItem unit = (UnitItem) unitCombo.getSelectedItem();
                    String courseId = course != null ? course.id() : "current-course";
                    String unitId = unit != null ? unit.id() : "all-units";

                    int intervalSec = parseIntSafe(intervalField.getText(), 45, 10, 600);
                    int jitterSec = parseIntSafe(jitterField.getText(), 12, 0, 120);

                    String hbPayload = String.format(Locale.ROOT,
                            "{\"courseId\":\"%s\",\"unitId\":\"%s\",\"durationSec\":%d,\"ts\":%d}",
                            escapeJson(courseId), escapeJson(unitId), intervalSec, System.currentTimeMillis() / 1000L);

                    boolean ok = false;
                    for (String ep : HEARTBEAT_ENDPOINTS) {
                        HttpOutcome out = httpClient.requestWithWafRetry("POST", ep, hbPayload, false, signal, this::appendLog);
                        if (out.is2xx()) {
                            ok = true;
                            break;
                        }
                    }

                    int count = cycleCounter.incrementAndGet();
                    setStatus(ok ? "运行中 · 第 " + count + " 次上报成功" : "上报未命中（请核对接口）", !ok);
                    appendLog("时长上报 [" + courseId + "/" + unitId + "] -> " + (ok ? "成功" : "未命中"));

                    if (accuracyCheck.isSelected()) {
                        double targetAcc = parseDoubleSafe(accuracyField.getText(), 85.0, 0.0, 100.0);
                        double accJitter = parseDoubleSafe(accuracyJitterField.getText(), 5.0, 0.0, 50.0);
                        double finalAcc = Utils.computeAccuracyWithJitter(targetAcc, accJitter);

                        String accPayload = String.format(Locale.ROOT,
                                "{\"courseId\":\"%s\",\"unitId\":\"%s\",\"accuracy\":%.1f}",
                                escapeJson(courseId), escapeJson(unitId), finalAcc);

                        for (String ep : ACCURACY_ENDPOINTS) {
                            HttpOutcome out = httpClient.requestWithWafRetry("POST", ep, accPayload, false, signal, this::appendLog);
                            if (out.is2xx()) {
                                appendLog(String.format(Locale.ROOT, "正确率上报已发送: %.1f%%（高审计风险）", finalAcc));
                                break;
                            }
                        }
                    }

                    long nextDelay = Utils.computeJitterMillis(intervalSec, jitterSec);
                    appendLog(String.format(Locale.ROOT, "等待 %.1f 秒后执行下一轮...", nextDelay / 1000.0));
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
            paused.set(false);
            CompletableFuture<Void> sig = activeCancelSignal;
            if (sig != null && !sig.isDone()) {
                sig.cancel(true);
            }
            ScheduledFuture<?> task = scheduledTask;
            if (task != null) {
                task.cancel(false);
            }
            SwingUtilities.invokeLater(() -> {
                startBtn.setText("开始刷时长");
                startBtn.setEnabled(true);
                pauseBtn.setEnabled(false);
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

        private static double parseDoubleSafe(String raw, double def, double min, double max) {
            try {
                double v = Double.parseDouble(raw.trim());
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
