package dev.eyf.netherlink.neoforge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.AdvancementEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * NetherLink MC 端（NeoForge 模组）。
 *
 * <p>职责与 Paper 端（{@code netherlink-plugin}）、Fabric 端（{@code netherlink-fabric}）
 * <b>完全一致</b>，协议也相同，三者接同一个 AstrBot 插件、服务端不用改配置：
 * <ol>
 *   <li>维护与 AstrBot 的 WebSocket 连接（见 {@link AstrBotWsClient}）</li>
 *   <li>MC → QQ：聊天 / 进服 / 退服 / 死亡 / 成就上报；唤醒词开头的聊天作为 bot_chat 上报</li>
 *   <li>QQ → MC：{@code chat} / {@code bot_reply} 下行整行文本广播到公屏；
 *       {@code command} 以控制台身份执行并回传输出</li>
 * </ol>
 *
 * <p>防循环由 AstrBot 侧通过 OneBot self_id 识别机器人自身消息，本端不做文本匹配。
 *
 * <p>⚠️ <b>与 Fabric 端的结构性差异只有事件注册这一块</b>：
 * <ul>
 *   <li>Fabric 是<b>静态事件总线</b>（{@code ServerMessageEvents.CHAT_MESSAGE.register(...)}），
 *       NeoForge 是<b>实例 + {@code @SubscribeEvent}</b> 注解，
 *       由 {@code NeoForge.EVENT_BUS.register(this)} 注册；</li>
 *   <li>Fabric <b>没有</b>「玩家获得成就」事件，只能用 mixin 注入
 *       {@code PlayerAdvancements.award}；NeoForge <b>有</b>
 *       {@link AdvancementEvent.AdvancementEarnEvent}——真正的「获得成就」，
 *       那条 mixin 因此整个不需要了。</li>
 * </ul>
 * 其余（WS 客户端 / 指令捕获 / § 码解析 / 配置）都是<b>加载器无关</b>的，
 * 从 Fabric 端原样搬来，见各自的类注释。
 */
@Mod(NetherLinkNeoForge.MODID)
public class NetherLinkNeoForge {

    public static final String MODID = "netherlink";

    public static final Logger LOGGER = LoggerFactory.getLogger("NetherLink");

    /** 与 AstrBot 握手时上报的服务器标识<b>兜底值</b>；实际取配置 {@code server-name}。
     *  （显示名不在本端控制，由 AstrBot 插件配置 {@code ws_ports} 里冒号前那段决定。） */
    public static final String SERVER_NAME = "mc";

    /** 当前实例。事件回调里拿不到 this（NeoForge 反射构造），故留一个静态引用。 */
    public static NetherLinkNeoForge INSTANCE;

    /** 服务端主线程执行器：操作世界/玩家必须在主线程上。 */
    private final MainThreadExecutor mainThread = new MainThreadExecutor();

    private final Gson gson = new Gson();
    private AstrBotWsClient wsClient;
    private MinecraftServer server;

    /** 游戏内机器人唤醒词，从配置读（以它开头的消息交给 AI）。 */
    private java.util.List<String> wakePrefixes = java.util.List.of();

    /** 握手时上报的服务器标识。 */
    private String serverName = SERVER_NAME;

    /** 动作层（确认卡 + steps 执行 + 点击回调）。服务端启动后非 null。 */
    private ActionFlow actionFlow;
    /** 查背包（inspect）。 */
    private InspectFlow inspectFlow;
    /** 本地菜单。 */
    private MenuFlow menuFlow;
    /** 组队（本地队伍）。服务端起来后非 null。 */
    private TeamFlow teamFlow;
    /** 物品基石（解析 id[组件] / 槽位 / 计数 / 合并）。 */
    private ItemTool itemTool;

    public NetherLinkNeoForge(IEventBus modEventBus, ModContainer modContainer) {
        INSTANCE = this;
        // ⚠️ 注册到**游戏事件总线**（NeoForge.EVENT_BUS），不是 modEventBus——
        // 聊天 / 进退服 / 死亡 / 成就 / 生命周期都是游戏事件。
        // modEventBus 管的是注册类事件（DeferredRegister 等），本项目一个都不用。
        NeoForge.EVENT_BUS.register(this);
        LOGGER.info("NetherLink(NeoForge) 已加载，等待服务端启动");
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /**
     * 服务端启动完成：此时才能拿到 {@link MinecraftServer}，也才能建连接。
     *
     * <p>⚠️ 用 {@code ServerStartedEvent} 而不是 {@code ServerStartingEvent}——
     * 后者触发时服务端还没跑起来（{@code isRunning()} 为假），
     * 建出来的连接会在第一条下行上踩到「服务器未就绪」。
     */
    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        this.server = event.getServer();
        mainThread.bind(server);

        // 配置从文件读（config/netherlink.json），与 Paper 端的 config.yml
        // 键名与默认值逐字对齐——见 NetherLinkConfig 的类注释。
        NetherLinkConfig cfg = NetherLinkConfig.load(FMLPaths.CONFIGDIR.get());

        this.wakePrefixes = parsePrefixes(cfg.wakePrefixesRaw);
        // ⚠️ serverName 必须传**配置里的**，不能传写死的常量 SERVER_NAME：
        // AstrBot 侧在 ws_ports 只填裸端口时，就是靠这个上报名区分服务器
        // （见 main.py 的 `server_id = bound_id or reported`）。传常量的话
        // 多服会全部自称 "mc"，互相顶掉连接。Paper 端一直用的是配置。
        this.serverName = cfg.serverName;
        this.itemTool = new ItemTool(server);
        this.actionFlow = new ActionFlow(server, itemTool);
        this.inspectFlow = new InspectFlow(server);
        this.menuFlow = new MenuFlow(server, actionFlow, itemTool, this::karmaOf,
                () -> wsClient != null && wsClient.isConnected(),
                FMLPaths.CONFIGDIR.get().resolve("netherlink-menu-data.json"));
        applyMenuConfig(cfg);
        this.menuFlow.loadData();     // 谁隐藏了自己的好感
        // 组队（TeamFlow）：数据在 netherlink-team-data.json；记分板镜像只是给名字上色
        this.teamFlow = new TeamFlow(server, actionFlow, LOGGER,
                FMLPaths.CONFIGDIR.get().resolve("netherlink-team-data.json"));
        teamFlow.configure(cfg);
        teamFlow.loadData();     // 队伍（netherlink-team-data.json）；顺手把队伍镜像到记分板，给成员名字上色
        teamFlow.setLabel(menuFlow.config().itemTeam);
        teamFlow.setMainMenu(menuFlow::openMainMenu);
        teamFlow.setDialogHost(menuFlow);   // 队伍页面是弹窗，画法与按钮回调用 MenuFlow 那一套
        // 菜单音效：点按钮的那一声在 ActionFlow 里放（队伍菜单的按钮也从那里过），办成 / 没办成的在队伍结果处放
        actionFlow.setMenuClickSound(menuFlow::playClick);
        actionFlow.setDialogPages(menuFlow::openDialogPage);   // G 键根菜单的点击 → 按玩家现开那一页
        teamFlow.setResultSounds(menuFlow::playSuccess, menuFlow::playFail);
        actionFlow.setResultSounds(menuFlow::playSuccess, menuFlow::playFail);   // AstrBot 确认卡的结果音
        if (teamFlow.enabled()) {
            menuFlow.setTeamOpener(teamFlow::openTeamMenu);   // 功能关着就不显示「组队」按钮
            menuFlow.setTeamProbe(teamFlow::hasTeam);         // 有队伍的人，主菜单那颗按钮叫「我的队伍」
        }

        // 地址怎么定在 WsAddress 里（三端逐字相同）：url 优先，没填才按 host / port 拼。
        // 配置写错时**不连、不重试**，把原因明说在启动日志里。
        java.util.List<String> hints = WsFailure.untouched(cfg.url, cfg.host, cfg.token, this.serverName);
        for (String hint : hints) {
            LOGGER.warn("NetherLink(NeoForge) 配置提醒：{}", hint);
        }
        WsAddress.Result address = WsAddress.resolve(cfg.url, cfg.host, cfg.port);
        if (address.valid()) {
            wsClient = new AstrBotWsClient(LOGGER, mainThread,
                    address.uri, cfg.token, this.serverName, hints);
            wsClient.connect();
            LOGGER.info("NetherLink(NeoForge) 已启用，目标 AstrBot: {}（唤醒词: {}，服务器标识: {}）",
                    address.uri, wakePrefixes, this.serverName);
        } else {
            LOGGER.error("NetherLink(NeoForge): 配置无效（{}），不连接 AstrBot。"
                    + "url 要以 ws:// 或 wss:// 开头，留空则按 host / port 连", address.error);
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (teamFlow != null) {
            teamFlow.clear();     // 撤掉记分板镜像，不留一服带颜色的名字
        }
        if (wsClient != null) {
            wsClient.shutdown();
        }
        LOGGER.info("NetherLink(NeoForge) 已卸载");
    }

    /**
     * 解析逗号分隔的唤醒词。
     *
     * <p>⚠️ 与 AstrBot 插件侧一样要处理**中文全角分隔符**：中文输入法下打出的
     * 常是全角逗号「，」或顿号「、」，直接 split(",") 会把整串当成一个词。
     * AstrBot 侧统一走 `_SEPARATORS` 归一化，这里做等价的处理。
     */
    static java.util.List<String> parsePrefixes(String raw) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        String normalized = raw
                .replace('，', ',').replace('、', ',')
                .replace('；', ',').replace(';', ',')
                .replace('　', ',')   // 全角空格
                .replace('：', ':');
        for (String p : normalized.split(",")) {
            String s = p.strip();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 游戏事件
    // ------------------------------------------------------------------

    /** 进服 / 退服。 */
    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        String name = nameOf(event.getEntity());
        report("join", name);
        // 问一声好感：本地菜单要显示（AstrBot 答一条 karma_update）
        queryKarma(java.util.List.of(name));
        if (teamFlow != null && event.getEntity() instanceof ServerPlayer sp) {
            teamFlow.onJoin(sp);
        }
    }

    @SubscribeEvent
    public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (menuFlow != null && event.getEntity() instanceof ServerPlayer sp) {
            menuFlow.onQuit(sp);
        }
        if (teamFlow != null && event.getEntity() instanceof ServerPlayer sp) {
            teamFlow.onQuit(sp);
        }
        karmaByName.remove(nameOf(event.getEntity()).toLowerCase(java.util.Locale.ROOT));
        report("leave", nameOf(event.getEntity()));
    }

    /** 聊天：唤醒词开头 → bot_chat，否则普通 chat。 */
    @SubscribeEvent
    public void onServerChat(ServerChatEvent event) {
        String name = event.getUsername();
        // 取**玩家输入的原文**（getRawText），与 Paper / Fabric 端行为一致
        // （那边取的是 AsyncChatEvent 的 message() / signedContent()）。
        // 不用 event.getMessage()——那是**渲染后**的 Component（含队伍前缀等）。
        String text = event.getRawText();
        // ---- 本地菜单优先（整条相等，排在唤醒词之前；触发后就地消费不上报）----
        if (menuFlow != null && menuFlow.isTrigger(text)) {
            mainThread.execute(() -> menuFlow.openMainMenu(event.getPlayer()));
            event.setCanceled(true);
            return;
        }

        for (String prefix : wakePrefixes) {
            if (text.startsWith(prefix)) {
                JsonObject o = new JsonObject();
                o.addProperty("type", "bot_chat");
                o.addProperty("player", name);
                o.addProperty("text", text);
                sendAsync(o);
                return;
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", "chat");
        o.addProperty("player", name);
        o.addProperty("text", text);
        sendAsync(o);
    }

    /** 队内 PVP 关着时队员之间打不到（TeamFlow 按队伍数据判断）；其它伤害原样放行。 */
    @SubscribeEvent
    public void onLivingIncomingDamage(LivingIncomingDamageEvent event) {
        if (event.getEntity() instanceof ServerPlayer victim && teamFlow != null
                && teamFlow.blocksPvp(victim, event.getSource())) {
            event.setCanceled(true);
        }
    }

    /** 死亡。 */
    @SubscribeEvent
    public void onLivingDeath(LivingDeathEvent event) {
        Entity entity = event.getEntity();
        if (!(entity instanceof ServerPlayer player)) {
            return; // 只报玩家，怪物死亡不上报
        }
        DamageSource source = event.getSource();
        Component deathMessage = source.getLocalizedDeathMessage(player);
        JsonObject o = new JsonObject();
        o.addProperty("type", "death");
        o.addProperty("player", player.getScoreboardName());
        o.addProperty("message", deathMessage.getString());
        sendAsync(o);
    }

    /**
     * 玩家<b>真正获得</b>成就。
     *
     * <p>⚠️ 这是 NeoForge 明显优于 Fabric 的一处：{@code AdvancementEvent} 有两个子类，
     * 语义泾渭分明——
     * <ul>
     *   <li>{@link AdvancementEvent.AdvancementEarnEvent} ← 玩家**真正达成**了成就</li>
     *   <li>{@link AdvancementEvent.AdvancementProgressEvent} ← 某条**判据**的进度变了</li>
     * </ul>
     * Fabric 没有前者，只能用 mixin 注入 {@code PlayerAdvancements.award}，
     * 还得自己过滤「award 返回 false」与「progress.isDone() 为假」——因为
     * {@code award} 对**每个判据**都会调一次，而「获得成就」的语义是**整体完成**。
     * 这里用 Earn 事件，那两条过滤**直接不需要了**。
     *
     * <p>⚠️ 但<b>另外两条过滤仍要保留</b>（与 Paper 端对齐，见下）。
     */
    @SubscribeEvent
    public void onAdvancementEarn(AdvancementEvent.AdvancementEarnEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        AdvancementHolder holder = event.getAdvancement();
        String key = holder.id().toString(); // 形如 "minecraft:story/mine_diamond"

        // ① 配方解锁不算成就。原版把配方解锁也做成成就（recipes/ 前缀），
        //    不过滤的话合成一次东西就通知 AI 一次。
        // ⚠️ 前缀要连**命名空间**一起判断，不能只看 path。
        if (key.contains(":recipes/") || key.startsWith("recipes/")) {
            return;
        }
        // ② 根成就是分类的**页签标题**（如 "story/root"），它不是玩家感知的成就，
        //    报上去只会让 AI 无意义地加好感。
        //
        //    ⚠️ 判据是「**有没有父成就**」，**不是**「display 是否为空」。
        //    实测（2026-09-28）：`minecraft:story/root` **是有 display 的**
        //    ——那正是成就页签的图标与标题。所以拿 display 判据**根本过滤不掉它**：
        //    探针实测收到了 `advancement='[Minecraft]' key='minecraft:story/root'`。
        //    （Fabric 端代码注释里写的「display 为 absent」是错的，本端不沿用。）
        if (holder.value().parent().isEmpty()) {
            return;
        }

        // 成就的显示名（本地化后的文本）
        String title = Advancement.name(holder).getString();
        reportAdvancement(player.getScoreboardName(), title, key);
    }

    /** 玩家名。{@code getEntity()} 的静态类型是 {@code Player}，不保证是服务端玩家。 */
    private static String nameOf(net.minecraft.world.entity.player.Player player) {
        return player == null ? "" : player.getScoreboardName();
    }

    // ------------------------------------------------------------------
    // 上行发送
    // ------------------------------------------------------------------
    private void report(String type, String player) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("player", player);
        sendAsync(o);
    }

    /** 玩家获得成就时的上报（由 {@link #onAdvancementEarn} 调用）。 */
    public void reportAdvancement(String player, String advancement, String key) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "advancement");
        o.addProperty("player", player);
        o.addProperty("advancement", advancement);
        // key 形如 "minecraft:story/mine_diamond"，与 Paper 端上报的字段一致
        // （那边是 advancement.getKey().getKey()；AstrBot 侧只用它做去重参考）
        o.addProperty("advancement_key", key);
        sendAsync(o);
    }

    /** 网络发送切到 IO 线程，别占着服务端主线程。 */
    void sendAsync(JsonObject payload) {
        final String json = payload.toString();
        mainThread.executeAsync(() -> {
            AstrBotWsClient c = wsClient;
            if (c == null) {
                LOGGER.warn("WS 客户端未就绪，丢弃消息: {}", json.substring(0, Math.min(60, json.length())));
                return;
            }
            c.send(json);
        });
    }

    // ------------------------------------------------------------------
    // 下行处理（已在主线程）
    // ------------------------------------------------------------------
    public void onWsMessage(String raw) {
        try {
            JsonObject data = gson.fromJson(raw, JsonObject.class);
            String type = data.has("type") ? data.get("type").getAsString() : "";
            switch (type) {
                case "chat", "bot_reply" -> broadcastLine(data);
                case "command" -> runCommand(data);
                case "action_offer" -> {
                    if (actionFlow != null) actionFlow.handleActionOffer(data);
                }
                // 即时执行（送礼收下）：不等玩家点，复核后直接执行；不私聊玩家，只回报结果
                case "action_run" -> {
                    if (actionFlow != null) actionFlow.handleActionRun(data);
                }
                // 好感同步：AstrBot 答复 karma_query、好感一变就推；本地菜单显示用
                case "karma_update" -> handleKarmaUpdate(data);
                case "inspect" -> {
                    if (inspectFlow != null) inspectFlow.handleInspect(data);
                }
                // 发卡前的快照：读槽位真实物品 + 试造物品（玩家还没看到卡）。
                case "item_snapshot" -> {
                    if (actionFlow != null) actionFlow.handleItemSnapshot(data);
                }
                // 整包清单：AstrBot 那边认物品、挑槽位，本端只如实报每一格是什么（只读）
                case "inventory" -> {
                    if (actionFlow != null) actionFlow.handleInventory(data);
                }
                default -> {
                    // hello 应答 / 未知类型，忽略
                }
            }
        } catch (Exception e) {
            LOGGER.warn("处理 WS 消息失败: {}", e.getMessage());
        }
    }

    /** 下行整行文本：AstrBot 已渲染好（含 § 染色码），这里解析后广播。 */
    private void broadcastLine(JsonObject data) {
        // `parts` 是**结构化**的那份（可选）：物品能染色 + 带 show_item 悬停；
        // 没有就照旧吃 legacy 文本（与 Paper / Fabric 端同口径）。
        if (data.has("parts")) {
            // 🔴 `player` 是**被服务的玩家名**（2026-10-16 加）：播报里的
            //    槽位条目（如 `modify_item` 的 `⌜旧剑⌝`）只有槽位名，本端得知道
            //    是谁的槽位才能把那件**真实物品**读出来造 hover。
            String who = data.has("player") ? data.get("player").getAsString() : "";
            renderParts(data.getAsJsonArray("parts"), who);
            return;
        }
        String line = data.has("line") ? data.get("line").getAsString() : "";
        if (line.isEmpty() || server == null) {
            return;
        }
        Component component = LegacyText.parse(line);
        server.getPlayerList().broadcastSystemMessage(component, false);
    }

    /**
     * 把 AstrBot 下发的结构化部件渲染成组件并广播（与 Paper / Fabric 端 renderParts 同口径）。
     * · text 部件：legacy 解析（带 § 码）· items 部件：蓝色 + show_item 悬停（count 夹 99）
     */
    private void renderParts(com.google.gson.JsonArray parts, String who) {
        net.minecraft.network.chat.MutableComponent out = Component.empty();
        // 玩家名 → ServerPlayer（读槽位要用）。拿不到就退化成纯文本（老行为）。
        final net.minecraft.server.level.ServerPlayer owner =
                (who == null || who.isEmpty() || server == null) ? null
                        : server.getPlayerList().getPlayerByName(who);
        for (com.google.gson.JsonElement pe : parts) {
            if (!pe.isJsonObject()) {
                continue;
            }
            JsonObject p = pe.getAsJsonObject();
            String type = p.has("type") ? p.get("type").getAsString() : "text";
            if ("items".equals(type) && p.has("items")) {
                for (com.google.gson.JsonElement ie : p.getAsJsonArray("items")) {
                    JsonObject it = ie.getAsJsonObject();
                    int n0 = it.has("count") ? it.get("count").getAsInt() : 1;
                    // 条目可能没有 id（槽位寻址出来的）—— 只能当纯文本，别 NPE
                    //    ⚠ 2026-10-16 补：帧里带了 `player` 且条目带 `slot` 时，
                    //    去读那格**真实物品** —— 那样 `modify_item` 的
                    //    `⌜旧剑⌝` 既能拿到真名字，也能挂上真实 hover。
                    if (!it.has("id")) {
                        net.minecraft.world.item.ItemStack real =
                                net.minecraft.world.item.ItemStack.EMPTY;
                        if (owner != null && it.has("slot") && itemTool != null) {
                            try {
                                real = ItemTool.readSlot(owner, it.get("slot").getAsString());
                            } catch (Exception e) {
                                real = net.minecraft.world.item.ItemStack.EMPTY;
                            }
                        }
                        String only = it.has("name") && !it.get("name").getAsString().isEmpty()
                                ? it.get("name").getAsString() : "?";
                        if (real != null && !real.isEmpty()) {
                            String realName = ItemTool.plain(real.getHoverName());
                            if (realName != null && !realName.isEmpty()) {
                                only = realName;
                            }
                            final net.minecraft.world.item.ItemStack freal = real;
                            out.append(Component.literal("⌜" + only + "⌝ ×" + n0)
                                    .withStyle(net.minecraft.ChatFormatting.AQUA)
                                    .withStyle(style -> style.withHoverEvent(
                                            new net.minecraft.network.chat.HoverEvent.ShowItem(
                                                    new net.minecraft.world.item.ItemStackTemplate(
                                                            freal.getItem().builtInRegistryHolder(),
                                                            Math.max(1, Math.min(n0, 99)),
                                                            freal.getComponentsPatch())))));
                            continue;
                        }
                        out.append(Component.literal("⌜" + only + "⌝ ×" + n0)
                                .withStyle(net.minecraft.ChatFormatting.AQUA));
                        continue;
                    }
                    String id = it.get("id").getAsString();
                    int n = n0;
                    String name = it.has("name") && !it.get("name").getAsString().isEmpty()
                            ? it.get("name").getAsString() : id;
                    String comps = it.has("components") && !it.get("components").isJsonNull()
                            ? it.get("components").getAsString() : "";
                    String full = id.contains(":") ? id : "minecraft:" + id;
                    net.minecraft.world.item.ItemStack show = comps.isEmpty()
                            ? net.minecraft.world.item.ItemStack.EMPTY
                            : (itemTool != null ? itemTool.buildItem(full, 1, comps)
                                    : net.minecraft.world.item.ItemStack.EMPTY);
                    if (show.isEmpty()) {
                        show = itemTool != null ? itemTool.buildItem(full,
                                Math.max(1, Math.min(n, 99)), "")
                                : net.minecraft.world.item.ItemStack.EMPTY;
                    }
                    // 🔴 名字再回落一道（2026-10-16）：AstrBot 没给 name 且
                    //    物品没改过名时用**物品的本地化名**，别在公屏上打英文 ID。
                    if (show != null && !show.isEmpty()) {
                        String nicer = ItemTool.plain(show.getHoverName());
                        if (nicer != null && !nicer.isEmpty()) {
                            name = nicer;
                        }
                    }
                    net.minecraft.network.chat.MutableComponent chunk =
                            Component.literal("⌜" + name + "⌝ ×" + n)
                                    .withStyle(net.minecraft.ChatFormatting.AQUA);
                    if (!show.isEmpty()) {
                        final net.minecraft.world.item.ItemStack fshow = show;
                        chunk = chunk.withStyle(style -> style
                                .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowItem(
                                        new net.minecraft.world.item.ItemStackTemplate(
                                                fshow.getItem().builtInRegistryHolder(),
                                                Math.max(1, Math.min(n, 99)),
                                                fshow.getComponentsPatch()))));
                    }
                    out.append(chunk);
                }
            } else if (p.has("text")) {
                out.append(LegacyText.parse(p.get("text").getAsString()));
            }
        }
        final Component rendered = out;
        mainThread.execute(() -> server.getPlayerList().broadcastSystemMessage(rendered, false));
    }

    /**
     * 以控制台身份执行一条指令并回传输出。
     *
     * <p>捕获方式是 {@code CommandSourceStack.withSource}：原版指令的反馈最终都会走
     * {@code CommandSource.sendSystemMessage(Component)}，所以把 Source 换成一个
     * 收集器就能拿到输出。权限给 {@code ALL_PERMISSIONS} 以等同于控制台。
     *
     * <p>⚠️ {@code performPrefixedCommand} 返回 **void**（不像 Bukkit 的
     * {@code dispatchCommand} 返回 boolean）。所以「是否执行成功」只能靠
     * **有没有捕获到回调信号**来判断——见 {@link CommandCapture} 的类注释。
     */
    private void runCommand(JsonObject data) {
        String id = data.has("id") ? data.get("id").getAsString() : java.util.UUID.randomUUID().toString();
        String rawCmd = data.has("cmd") ? data.get("cmd").getAsString() : "";
        String cmd = rawCmd.startsWith("/") ? rawCmd.substring(1) : rawCmd;

        if (server == null || cmd.isBlank()) {
            sendCommandResult(id, false, "服务器未就绪或指令为空");
            return;
        }

        CommandCapture capture = new CommandCapture();
        try {
            var source = server.createCommandSourceStack()
                    .withSource(capture)    // ① 收指令输出文本
                    .withCallback(capture)  // ② 收成功/失败信号（文本那路不区分成败）
                    .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS);
            server.getCommands().performPrefixedCommand(source, cmd);
            // 「执行了但无输出」是正常成功（tp / kill / say 都不给执行者反馈），
            // 不能把 output 为空当成失败——成败只看 capture 收到的信号。
            sendCommandResult(id, capture.ok(), capture.text());
        } catch (Exception e) {
            // 抛异常 = 明确失败。必须如实上报，否则 AstrBot 侧会当成功照扣好感
            // （Paper 端踩过：那边曾无条件报 ok=true）。
            sendCommandResult(id, false, "执行异常: " + e.getMessage());
        }
    }

    /**
     * NeoForge 有现成的自定义点击事件（原版 26.3 的 ClickEvent.Custom 通道）——
     * Fabric 端要 mixin 拦截，这里直接订阅即可。带 player、可取消。
     */
    @SubscribeEvent
    public void onCustomClickAction(
            net.neoforged.neoforge.event.entity.player.CustomClickActionEvent event) {
        try {
            if (!event.getIdentifier().getNamespace().equals("netherlink")) {
                return;   // 不是我们的，走原版逻辑
            }
            event.setCanceled(true);
            if (actionFlow == null) {
                return;
            }
            actionFlow.onClick(event.getPlayer(), event.getIdentifier(),
                    java.util.Optional.ofNullable(event.getPayload()));
        } catch (Exception e) {
            LOGGER.warn("处理自定义点击失败（忽略）: {}", e.getMessage());
        }
    }

    /** 按名字查在线玩家。 */
    public ServerPlayer findPlayer(String name) {
        return server == null ? null : server.getPlayerList().getPlayerByName(name);
    }

    /** 供服务层用的主线程调度。 */
    void runOnMainThread(Runnable r) {
        mainThread.execute(r);
    }

    // ------------------------------------------------------------------
    // 好感（数只有 AstrBot 有；这里是它推来的一份副本，给本地菜单显示用）
    // ------------------------------------------------------------------

    /** 游戏名（小写）→ 好感。AstrBot 推来 / 答复过才有；玩家退服就忘。 */
    private final java.util.Map<String, Integer> karmaByName =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 问 AstrBot：这些玩家现在好感是多少（它逐个回一条 `karma_update`）。 */
    private void queryKarma(java.util.List<String> players) {
        if (players.isEmpty()) {
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", "karma_query");
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String p : players) {
            arr.add(p);
        }
        o.add("players", arr);
        sendAsync(o);
    }

    /** 与 AstrBot 的握手发完了：把在线玩家的好感问一遍（重启 / 重连后本地是空的）。 */
    public void onAstrBotReady() {
        mainThread.execute(() -> {
            if (server == null) {
                return;
            }
            java.util.List<String> names = new java.util.ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                names.add(p.getScoreboardName());
            }
            queryKarma(names);
        });
    }

    /** 某个玩家现在的好感；AstrBot 还没说过就是 null（连着时菜单显示「还没同步」，没连上显示「未连接服务器无法查询」）。 */
    Integer karmaOf(String playerName) {
        if (playerName == null || playerName.isEmpty()) {
            return null;
        }
        return karmaByName.get(playerName.toLowerCase(java.util.Locale.ROOT));
    }

    private void handleKarmaUpdate(JsonObject data) {
        if (!data.has("player") || !data.has("karma")
                || !data.get("karma").getAsJsonPrimitive().isNumber()) {
            return;
        }
        String name = data.get("player").getAsString();
        if (name.isEmpty()) {
            return;
        }
        karmaByName.put(name.toLowerCase(java.util.Locale.ROOT), data.get("karma").getAsInt());
    }

    /** 把配置里的菜单键套到 MenuFlow（键缺失用默认值）。 */
    private void applyMenuConfig(NetherLinkConfig cfg) {
        MenuFlow.MenuConfig m = menuFlow.config();
        m.enable = cfg.menuEnable;
        m.triggers = parsePrefixes(cfg.menuTriggersRaw);
        if (!cfg.menuTitle.isEmpty()) m.title = cfg.menuTitle;
        if (!cfg.menuItemTeleportPlayer.isEmpty()) m.itemTeleportPlayer = cfg.menuItemTeleportPlayer;
        if (!cfg.menuItemTeleportDeath.isEmpty()) m.itemTeleportDeath = cfg.menuItemTeleportDeath;
        if (!cfg.menuItemTeleportRespawn.isEmpty()) m.itemTeleportRespawn = cfg.menuItemTeleportRespawn;
        if (!cfg.menuItemShowItem.isEmpty()) m.itemShowItem = cfg.menuItemShowItem;
        m.giftEnable = cfg.menuGiftEnable;
        if (!cfg.menuItemGift.isEmpty()) m.itemGift = cfg.menuItemGift;
        if (!cfg.menuItemTeam.isEmpty()) m.itemTeam = cfg.menuItemTeam;
        m.cooldownSec = cfg.menuCooldownSec;
        m.playerPageSize = cfg.menuPlayerPageSize;
        if (!cfg.menuItemEnderChest.isEmpty()) m.itemEnderChest = cfg.menuItemEnderChest;
        m.enderChestEnable = cfg.menuEnderChestEnable;
        if (!cfg.menuItemAnvil.isEmpty()) m.itemAnvil = cfg.menuItemAnvil;
        m.anvilEnable = cfg.menuAnvilEnable;
        m.anvilCooldownSec = Math.max(0L, cfg.menuAnvilCooldown);
        if (!cfg.menuItemWelfare.isEmpty()) m.itemWelfare = cfg.menuItemWelfare;
        m.foodEnable = cfg.menuFoodEnable;
        m.foodCooldownSec = Math.max(0L, cfg.menuFoodCooldown);
        m.bowEnable = cfg.menuBowEnable;
        m.bowCooldownSec = Math.max(0L, cfg.menuBowCooldown);
        m.arrowEnable = cfg.menuArrowEnable;
        m.arrowCooldownSec = Math.max(0L, cfg.menuArrowCooldown);
        m.weaponEnable = cfg.menuWeaponEnable;
        m.weaponCooldownSec = Math.max(0L, cfg.menuWeaponCooldown);
        // 三个音效：空 = 不响，认不出的用默认值（与 Paper 端同一口径）
        menuFlow.applySounds(cfg.menuSoundClick, cfg.menuSoundSuccess, cfg.menuSoundFail);
    }

    private void sendCommandResult(String id, boolean ok, String output) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "command_result");
        o.addProperty("id", id);
        // ok 是 AstrBot 侧判断「是否退费」的**唯一**依据：false = 这次执行明确失败，必须退费。
        o.addProperty("ok", ok);
        o.addProperty("output", output);
        sendAsync(o);
    }
}
