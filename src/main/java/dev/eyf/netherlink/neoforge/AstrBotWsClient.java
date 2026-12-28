package dev.eyf.netherlink.neoforge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;

/**
 * WebSocket 客户端：作为客户端主动连入 AstrBot 插件的 WS 服务端。
 *
 * <p>与 Paper / Fabric 端用的是**同一套 JDK API**（{@code java.net.http.WebSocket}），
 * 逻辑一一对应；这里用 JDK 的 {@link ScheduledExecutorService}（NeoForge 是原版环境，
 * 没有 Bukkit 调度器）。
 *
 * <p><b>2026-12-25 重连修复</b>：onError 也排重连、握手发送失败即关闭并重连、
 * 单飞重连、心跳只起一次、退避按秒计算、只有当前连接的死讯才排重连
 * （与 Paper / Fabric 端同一次修复）。
 */
public final class AstrBotWsClient implements WebSocket.Listener {

    private final Logger logger;
    private final URI uri;
    private final String token;
    /** 握手时上报的服务器标识（必须来自配置，不能用写死的常量）。 */
    private final String serverName;
    private final HttpClient http;
    /** 回调进游戏主线程用（操作世界/玩家必须在服务端线程上）。 */
    private final MainThreadExecutor mainThread;

    private volatile ScheduledExecutorService scheduler = newScheduler();

    private volatile WebSocket socket;
    private volatile boolean shuttingDown = false;
    private volatile int retryDelay = 3; // 秒，指数退避：3 -> 6 -> 10（上限 10）

    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatStarted = new AtomicBoolean(false);
    /** 连续失败几次了；连上后清零。 */
    private int failures;
    /** 上一次打过的完整说明：一样的原因不再重复打。 */
    private String lastExplain;
    /** 还没改过的默认配置（启动时算好，第一次连接失败时一并打出来）。 */
    private final List<String> configHints;

    /** @param uri 由 {@link WsAddress#resolve} 解析好的地址（{@code ws://} 或 {@code wss://}）。 */
    public AstrBotWsClient(Logger logger, MainThreadExecutor mainThread,
                           URI uri, String token, String serverName, List<String> configHints) {
        this.logger = logger;
        this.mainThread = mainThread;
        this.token = token;
        this.serverName = serverName;
        this.uri = uri;
        this.configHints = configHints;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    private static ScheduledExecutorService newScheduler() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "NetherLink-WS");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean isConnected() {
        WebSocket s = socket;
        return s != null && !s.isOutputClosed();
    }

    /** 发送一行 JSON 到 AstrBot；未连接或发送失败时返回 false。 */
    public boolean send(String json) {
        WebSocket s = socket;
        if (s == null || s.isOutputClosed()) {
            return false;
        }
        try {
            CompletableFuture<?> future = s.sendText(json, true);
            if (future != null) {
                future.whenComplete((v, err) -> {
                    if (err != null) {
                        failAndReconnect(s, err);
                    }
                });
            }
            return true;
        } catch (Throwable t) {
            failAndReconnect(s, t);
            return false;
        }
    }

    /** 建立连接并开始后台重连循环（异步）。 */
    public void connect() {
        shuttingDown = false;
        connecting.set(false);
        reconnectScheduled.set(false);
        if (scheduler.isShutdown()) {
            scheduler = newScheduler();
            heartbeatStarted.set(false);
        }
        attemptConnect();
    }

    private void attemptConnect() {
        if (shuttingDown) {
            return;
        }
        if (isConnected()) {
            return; // 已有健康连接：迟到的重连定时器不该再开一条
        }
        if (!connecting.compareAndSet(false, true)) {
            return; // 已有一个尝试在飞
        }
        reconnectScheduled.set(false);
        logger.info("正在连接 AstrBot: {}", uri);
        http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(uri, this)
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        connecting.set(false);
                        logConnectFailure(err);
                        scheduleReconnect();
                        return;
                    }
                    if (shuttingDown) {
                        connecting.set(false);
                        closeQuietly(ws);
                        return;
                    }
                    socket = ws;
                    retryDelay = 3;
                    int failedBefore = failures;
                    failures = 0;
                    lastExplain = null;
                    if (ws.isOutputClosed() || ws.isInputClosed()) {
                        // 回调可能早于这里执行：连接在登记之前就被对端关了。
                        // 不检查的话会把一个死 socket 留在字段里。
                        failAndReconnect(ws, new IllegalStateException("连接在握手前已关闭"));
                        return;
                    }
                    CompletableFuture<?> hello;
                    try {
                            // features：这版插件会的能力位。AstrBot 见不到 enchant_merge 就不发
                            // 附魔增删（老版本把它当整包组件，改一次冲掉一套）。
                        hello = ws.sendText("{\"type\":\"hello\",\"token\":\"" + token
+ "\",\"server_name\":\"" + serverName + "\",\"features\":[\"enchant_merge\"]}", true);
                    } catch (Throwable t) {
                        failAndReconnect(ws, t);
                        return;
                    }
                    if (hello != null) {
                        hello.whenComplete((v, e) -> {
                            if (e != null) {
                                failAndReconnect(ws, e);
                                return;
                            }
                            // 握手发出去了：把在线玩家的好感问一遍（本地菜单显示用）。
                            // hello 排在前面，AstrBot 那边先鉴权后处理，顺序有保证
                            if (socket == ws) {
                                NetherLinkNeoForge.INSTANCE.onAstrBotReady();
                            }
                        });
                    }
                    logger.info("已连接 AstrBot，握手已发送{}",
                            failedBefore > 0 ? "（之前连续失败 " + failedBefore + " 次）" : "");
                    startHeartbeat();
                    connecting.set(false);
                });
    }

    /**
     * 连接或握手失败：清掉当前 socket 并安排重连。
     *
     * <p>只对**当前连接**生效。陈旧连接的迟到回调说明不了当前连接的健康状况：
     * 据此重连会在新连接好好的时候再开一条，服务端踢掉旧的，旧的 onClose 又排
     * 重连 —— 每个退避周期来一次、永不停。
     */
    private void failAndReconnect(WebSocket ws, Throwable cause) {
        if (socket != ws) {
            closeQuietly(ws);
            return;
        }
        socket = null;
        connecting.set(false);
        logger.warn("与 AstrBot 的连接失败，准备重连: {}", described(cause));
        closeQuietly(ws);
        scheduleReconnect();
    }

    /**
     * 连接失败：第一次、以及原因变了的时候打完整说明（是什么问题、怎么办），之后每次只打一行带次数的
     * 短日志，免得每 10 秒刷一屏同一段话。原因与办法的措辞在 WsFailure 里（三端逐字相同）。
     */
    private void logConnectFailure(Throwable err) {
        failures++;
        String why = WsFailure.explain(err, uri);
        String head = "连接 AstrBot 失败（" + uri + "，第 " + failures + " 次，稍后自动重试）";
        if (why == null) {
            logger.warn("{}: {}", head, err);
        } else if (!why.equals(lastExplain)) {
            lastExplain = why;
            logger.warn("{}: {}", head, why);
            for (String hint : configHints) {
                logger.warn("    配置提醒：{}", hint);
            }
        } else {
            logger.warn("{}，原因同上一条（{}）", head, WsFailure.label(err));
        }
    }

    /** 把翻译出来的原因接在原始报错后面；认不出来就只有原始报错。 */
    private String described(Throwable error) {
        String raw = error.getMessage();
        String why = WsFailure.explain(error, uri);
        return (raw == null ? error.toString() : raw) + (why == null ? "" : "。" + why);
    }

    /** 关闭码的解释，前面带句号；不认识的码是空串。 */
    private static String closeNote(int statusCode) {
        String why = WsFailure.explainClose(statusCode);
        return why == null ? "" : "。" + why;
    }

    private void scheduleReconnect() {
        if (shuttingDown) {
            return;
        }
        if (!reconnectScheduled.compareAndSet(false, true)) {
            return;
        }
        int delay = retryDelay;
        // 上限取 10 秒而不是常见的 60 秒：一次重连只是 TCP 握手，代价极小；
        // 而 AstrBot 重启完之后 MC 端还要多等最多一分钟，是玩家能感知的损失。
        retryDelay = (int) Math.min(retryDelay * 2L, 10L);
        try {
            scheduler.schedule(() -> {
                reconnectScheduled.set(false);
                attemptConnect();
            }, delay, TimeUnit.SECONDS);
        } catch (Throwable e) {
            reconnectScheduled.set(false);
            logger.warn("安排重连失败（调度器可能已关闭）: {}", e.getMessage());
        }
    }

    private void startHeartbeat() {
        if (!heartbeatStarted.compareAndSet(false, true)) {
            return;
        }
        scheduler.scheduleAtFixedRate(() -> {
            try {
                if (!shuttingDown && isConnected()) {
                    send("{\"type\":\"heartbeat\"}");
                }
            } catch (Exception e) {
                logger.warn("心跳发送失败: {}", e.getMessage());
            }
        }, 15, 15, TimeUnit.SECONDS);
    }

    public void shutdown() {
        shuttingDown = true;
        connecting.set(false);
        reconnectScheduled.set(false);
        WebSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (Throwable ignored) {
                // 关闭失败不影响卸载
            }
        }
        scheduler.shutdownNow();
    }

    private static void closeQuietly(WebSocket ws) {
        if (ws == null) {
            return;
        }
        try {
            ws.abort();
        } catch (Throwable ignored) {
            // 已关闭
        }
    }

    // ------------------------------------------------------------------
    // WebSocket.Listener 回调（在 HttpClient 的线程上触发）
    // ------------------------------------------------------------------
    @Override
    public void onOpen(WebSocket ws) {
        ws.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        String msg = data.toString();
        try {
            mainThread.execute(() -> {
                try {
                    NetherLinkNeoForge.INSTANCE.onWsMessage(msg);
                } catch (Throwable e) {
                    logger.warn("处理 WS 消息失败: {}", e.getMessage());
                }
            });
        } catch (Throwable e) {
            logger.warn("投递 WS 消息到主线程失败: {}", e.getMessage());
        } finally {
            // 必须补回 request(1)：接收是「按需拉取」的。
            ws.request(1);
        }
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
        try {
            ws.sendPong(message);
        } catch (Throwable ignored) {
            // 输出侧已关时会抛；onClose/onError 会接手
        }
        ws.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
        ws.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
        logger.warn("与 AstrBot 的连接关闭: {} {}{}", statusCode, reason, closeNote(statusCode));
        if (socket != ws) {
            return null; // 陈旧连接的关闭，与当前连接无关
        }
        socket = null;
        scheduleReconnect();
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
        // 🔴 onError 也必须排重连：AstrBot 重启导致 TCP RST 时，JDK 只回调这条、
        //    不回调 onClose（JDK 25 实测）；不排重连就是永久断连。
        logger.warn("WS 错误: {}", described(error));
        if (socket != ws) {
            closeQuietly(ws);
            return; // 陈旧连接的错误，与当前连接无关
        }
        socket = null;
        closeQuietly(ws);
        scheduleReconnect();
    }
}
